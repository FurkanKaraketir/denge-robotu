// Denge Robotu v2 - serial console, Wi-Fi (UDP + web page) and ESP-NOW glove link.
//
// Phone app protocol (UDP, robot = 192.168.4.1, port UDP_PORT):
//   phone -> robot  one text command per packet. Send "hello" at least every 2 s as a heartbeat;
//                   the robot then streams telemetry to that address. Any other command
//                   ("FORWARD", "move 1.0", "DOCK", "rate 5", ...) is run and answered with a text reply.
//                   Motion commands are the glove's words (protocol.h).
//   robot -> phone  one JSON object per packet (see telemetryJson) at TELEMETRY_HZ_DEFAULT,
//                   changeable with "rate <hz>".
#include "comms.h"
#include "config.h"
#include "hw.h"
#include "params.h"
#include "protocol.h"
#include <WiFi.h>
#include <WiFiUdp.h>
#include <WebServer.h>
#include <esp_now.h>
#include <esp_wifi.h>
#include <esp_mac.h>

static WiFiUDP udp;
static const char *bootReason = "?";   // why the last run ended (esp_reset_reason), sent in telemetry
static WebServer web(80);

struct UdpClient { IPAddress ip; uint16_t port; uint32_t lastMs; bool used; };
static UdpClient clients[4];
static float telemetryHz = TELEMETRY_HZ_DEFAULT;
static uint32_t lastTelemetryMs = 0;
static uint32_t telemetrySeq = 0;

static bool calPending = false;          // a "cal" is running: report its result when calCount moves
static uint16_t calCountAtStart = 0;
static bool dirPending = false;          // same for "dirtest"
static uint16_t dirCountAtStart = 0;

static float serialStreamHz = 0;
static uint32_t lastSerialStreamMs = 0;
static char serialLine[96];
static uint8_t serialLen = 0;

static volatile uint32_t lastGloveMs = 0;
static volatile bool gloveSeen = false;
static const uint8_t gloveMac[6] = GLOVE_MAC;
// The glove sends the hand's current gesture every 50 ms; the robot acts when it changes.
static volatile int8_t gloveCur = WORD_NONE;     // gesture last acted on
static volatile int8_t gloveCand = WORD_NONE;    // gesture being confirmed
static volatile uint8_t gloveCandN = 0;
static volatile bool gloveMoving = false;        // gloveHold: a motion the glove started may still be running

static const CmdType WORD_CMD[] = {CMD_STOP, CMD_FORWARD, CMD_BACKWARD, CMD_LEFT, CMD_RIGHT};   // by CmdWord

// Print that collects text, for replies sent as one UDP packet or HTTP response
class BufPrint : public Print {
 public:
  String s;
  size_t write(uint8_t c) override { s += (char)c; return 1; }
};

static const char *srcName(CmdSource s) {
  switch (s) {
    case SRC_SERIAL: return "serial";
    case SRC_UDP: return "app";
    case SRC_WEB: return "web";
    case SRC_GLOVE: return "glove";
  }
  return "?";
}

size_t telemetryJson(char *buf, size_t n, const Telemetry &t) {
  uint32_t gAge = gloveSeen ? millis() - lastGloveMs : 0xFFFFFFFF;
  int len = snprintf(buf, n,
    "{\"t\":%lu,\"seq\":%lu,\"state\":\"%s\",\"motion\":\"%s\","
    "\"tilt\":%.2f,\"tilt_ref\":%.2f,\"tilt_rate\":%.1f,\"yaw\":%.1f,"
    "\"speed\":%.3f,\"x\":%.3f,\"dist\":%.3f,"
    "\"vbat\":%.2f,\"batt\":%d,\"charging\":%s,\"docked\":%s,\"vdock\":%.2f,"
    "\"ir\":[%u,%u],\"dock\":\"%s\",\"cmd\":\"%s\",\"cmd_src\":\"%s\",\"cmd_n\":%lu,"
    "\"glove_age\":%ld,\"uL\":%.2f,\"uR\":%.2f,\"loop_us\":%lu,\"imu_err\":%lu,\"cal\":\"%s\",\"boot\":\"%s\"}",
    (unsigned long)t.ms, (unsigned long)telemetrySeq, stateName(t.state), motionName(t.motion),
    t.pitch, t.thetaRef, t.pitchRate, t.yaw,
    t.speed, t.x, t.dist,
    t.vbat, t.battPct, t.charging ? "true" : "false", t.docked ? "true" : "false", t.vdock,
    t.irL, t.irR, dockName(t.dock), cmdName(t.lastCmd), srcName(t.lastSrc), (unsigned long)t.cmdCount,
    gAge == 0xFFFFFFFF ? -1L : (long)gAge, t.uL, t.uR, (unsigned long)t.loopUsMax, (unsigned long)t.imuErrors,
    calName(t.cal), bootReason);
  return len < 0 ? 0 : ((size_t)len < n ? (size_t)len : n - 1);
}

static void post(CmdType type, CmdSource src, float a = 0, float b = 0) {
  if (src != SRC_GLOVE) gloveMoving = false;   // another source took over: a level hand must not stop that
  Command c{type, a, b, src};
  controlPost(c);
}

static void printHelp(Print &out) {
  out.print(
    "motion : FORWARD  BACKWARD  LEFT  RIGHT  STOP  move <m>  turn <deg>\n"
    "dock   : DOCK  UNDOCK\n"
    "info   : status  params  help\n"
    "tune   : set <name> <value>  save  defaults  trim (robot held at its balance point)\n"
    "         cal (then hold it upright at its balance point, still, ~3 s: gyro + IMU offset, saved)\n"
    "test   : dirtest (wheels off the floor: checks motor + encoder directions, says what to set)\n"
    "         test l|r [-1..1] (1 s)  stream <hz> (serial JSON, 0 = off)  reset (odometer)\n"
    "         i2c (lists what answers on the IMU bus; motors off)  imu (raw accel/gyro per chip axis)\n"
    "         acal (x3, robot still in 3 different pitch poses: accelerometer offsets; then cal)  acal clear\n"
    "app    : hello (UDP heartbeat)  rate <hz> (telemetry rate)\n");
}

// ---------------- "acal": accelerometer offsets ----------------
// Three still poses, each a different pitch (rotation about the axle only): e.g. lying on its front,
// lying on its back, leaning ~30 deg against a wall. Gravity then traces a circle in the chip's
// forward/up plane; the circle's centre is the offset on those two axes, the axle axis offset is
// its mean (it should read 0 g in every such pose).
static float acalPts[3][3];
static uint8_t acalN = 0;

static void acalCommand(const char *arg, Print &out) {
  if (arg && !strcasecmp(arg, "clear")) {
    acalN = 0;
    P.accOffX = P.accOffY = P.accOffZ = 0;
    out.println("ok acal cleared: offsets 0 (not saved). Run cal again, then save");
    return;
  }
  Telemetry t; controlSnapshot(t);
  if (t.state != ST_IDLE && t.state != ST_FALLEN) {
    out.printf("acal: only with the motors off (now %s). Lay the robot down, then acal\n", stateName(t.state));
    return;
  }
  float a[3], gMax;
  if (!imuAccelAverage(a, gMax, 100)) { out.println("acal: IMU read failed, try again"); return; }
  if (gMax > 8.0f) { out.printf("acal: the robot moved (%.0f deg/s). Keep it still and send acal again\n", gMax); return; }
  for (int k = 0; k < 3; k++) acalPts[acalN][k] = a[k];
  acalN++;
  out.printf("acal pose %d/3: X %+.3f  Y %+.3f  Z %+.3f g\n", acalN, a[0], a[1], a[2]);
  if (acalN < 3) {
    out.println(acalN == 1 ? "   now lay it on its back (or another pitch angle far from the first), keep still, acal"
                           : "   now a third pitch angle, e.g. leaning ~30 deg against a wall, keep still, acal");
    return;
  }
  acalN = 0;
  const int F = IMU_FWD_AXIS, U = IMU_UP_AXIS, S = 3 - IMU_FWD_AXIS - IMU_UP_AXIS;
  float y1 = acalPts[0][F], z1 = acalPts[0][U], y2 = acalPts[1][F], z2 = acalPts[1][U], y3 = acalPts[2][F], z3 = acalPts[2][U];
  float d = 2 * (y1 * (z2 - z3) + y2 * (z3 - z1) + y3 * (z1 - z2));
  if (fabsf(d) < 0.2f) { out.println("acal failed: the three poses were too alike. Use pitches far apart, send acal 3 times again"); return; }
  float s1 = y1 * y1 + z1 * z1, s2 = y2 * y2 + z2 * z2, s3 = y3 * y3 + z3 * z3;
  float cy = (s1 * (z2 - z3) + s2 * (z3 - z1) + s3 * (z1 - z2)) / d;
  float cz = (s1 * (y3 - y2) + s2 * (y1 - y3) + s3 * (y2 - y1)) / d;
  float r = sqrtf((y1 - cy) * (y1 - cy) + (z1 - cz) * (z1 - cz));
  float cs = (acalPts[0][S] + acalPts[1][S] + acalPts[2][S]) / 3;
  if (r < 0.75f || r > 1.25f || fabsf(cy) > 0.5f || fabsf(cz) > 0.5f || fabsf(cs) > 0.5f) {
    out.printf("acal failed: result does not look right (offsets %.2f %.2f %.2f g, radius %.2f g). "
               "Poses must differ only in pitch (rotation about the axle). Send acal 3 times again\n", cy, cz, cs, r);
    return;
  }
  float off[3];
  off[F] = cy; off[U] = cz; off[S] = cs;
  P.accOffX = off[0]; P.accOffY = off[1]; P.accOffZ = off[2];
  out.printf("ok acal: offsets X %+.3f  Y %+.3f  Z %+.3f g (gravity radius %.3f g; not saved).\n"
             "   NOW run cal (the balance point moves with the new offsets); cal saves everything.\n",
             P.accOffX, P.accOffY, P.accOffZ, r);
}

void runCommand(const char *lineIn, Print &out, CmdSource src) {
  char line[96];
  strncpy(line, lineIn, sizeof(line) - 1);
  line[sizeof(line) - 1] = 0;
  char *save = nullptr;
  char *cmd = strtok_r(line, " \t\r\n", &save);
  if (!cmd) return;
  char *a1 = strtok_r(nullptr, " \t\r\n", &save);
  char *a2 = strtok_r(nullptr, " \t\r\n", &save);
  for (char *p = cmd; *p; p++) *p = tolower(*p);

  auto is = [&](const char *a, const char *b = nullptr) { return !strcmp(cmd, a) || (b && !strcmp(cmd, b)); };

  CmdWord w = cmdWordFromMsg((const uint8_t *)cmd, strlen(cmd));
  if (w != WORD_NONE)           { post(WORD_CMD[w], src);  out.printf("ok %s\n", CMD_WORDS[w]); }
  else if (is("dock"))          { post(CMD_DOCK, src);     out.println("ok DOCK"); }
  else if (is("undock"))        { post(CMD_UNDOCK, src);   out.println("ok UNDOCK"); }
  else if (is("move") && a1)    { post(CMD_MOVE, src, atof(a1)); out.printf("ok move %s\n", a1); }
  else if (is("turn") && a1)    { post(CMD_TURN, src, atof(a1)); out.printf("ok turn %s\n", a1); }
  else if (is("reset"))         { post(CMD_RESET_ODO, src); out.println("ok reset"); }
  else if (is("hello"))         { out.println("ok hello"); }
  else if (is("status")) {
    Telemetry t; controlSnapshot(t);
    char buf[640]; telemetryJson(buf, sizeof(buf), t);
    out.println(buf);
  }
  else if (is("params"))        { paramsPrint(out); }
  else if (is("set") && a1 && a2) {
    if (paramsSet(a1, atof(a2))) out.printf("ok %s = %g (\"save\" to keep it)\n", a1, atof(a2));
    else out.printf("unknown parameter %s (see \"params\")\n", a1);
  }
  else if (is("save"))          { out.println(paramsSave() ? "ok saved" : "save failed"); }
  else if (is("defaults"))      { paramsDefaults(); out.println("ok defaults loaded (not saved)"); }
  else if (is("trim")) {
    Telemetry t; controlSnapshot(t);
    if (t.state != ST_IDLE) { out.println("trim: only while idle. Hold the robot still at its balance point, then send trim"); }
    else { P.trim = t.pitch; out.printf("ok trim = %.2f deg (\"save\" to keep it)\n", P.trim); }
  }
  else if (is("cal", "calibrate")) {
    Telemetry t; controlSnapshot(t);
    if (t.state == ST_CAL) { out.println("cal: already running"); }
    else if (t.state == ST_FAULT) {
      out.println("cal: not now, the IMU is not answering (fault). Fix its wiring first: send i2c to see what is on the bus");
    }
    else if (t.state != ST_IDLE && t.state != ST_FALLEN) {
      out.printf("cal: only with the motors off (now %s). Send stop, lay the robot down, then cal\n", stateName(t.state));
    } else {
      calCountAtStart = t.calCount;
      calPending = true;
      post(CMD_CALIBRATE, src);
      out.println("ok cal: hold the robot upright at its balance point and keep it still (about 3 s).\n"
                  "   It starts balancing right after, if you keep holding it.");
    }
  }
  else if (is("dirtest")) {
    Telemetry t; controlSnapshot(t);
    if (t.state != ST_IDLE && t.state != ST_FALLEN && t.state != ST_BALANCE) {
      out.printf("dirtest: not now (%s). Wait until it is idle or balancing, then dirtest\n", stateName(t.state));
    } else {
      dirCountAtStart = t.dirCount;
      dirPending = true;
      post(CMD_DIRTEST, src);
      out.println("ok dirtest: WHEELS OFF THE FLOOR. Left wheel forward 0.8 s, then right. Watch which way each turns.\n"
                  "   Balancing stays off afterwards until the robot has been laid down once.");
    }
  }
  else if (is("test")) {
    if (!a1 || !strchr("lLrR", a1[0])) {
      out.println("usage: test l|r [-1..1]   e.g. test l 0.3 (1 s, wheels off the floor)");
    } else {
      float side = (a1[0] == 'r' || a1[0] == 'R') ? 1 : 0;
      float u = a2 ? atof(a2) : 0.3f;
      post(CMD_TEST_MOTOR, src, u, side);
      out.printf("ok test %s %.2f (1 s; balancing stays off afterwards until the robot has been laid down once)\n",
                 side ? "right" : "left", u);
    }
  }
  else if (is("i2c", "scan")) {
    Telemetry t; controlSnapshot(t);
    // the control task reads the IMU at 200 Hz while the motors run; a scan would stall it
    if (t.state != ST_IDLE && t.state != ST_FALLEN && t.state != ST_FAULT) {
      out.printf("i2c: only with the motors off (now %s). Send stop, lay the robot down, then i2c\n", stateName(t.state));
    } else i2cScan(out);
  }
  else if (is("imu"))           { imuPrintRaw(out); }
  else if (is("acal"))          { acalCommand(a1, out); }
  else if (is("stream"))        { serialStreamHz = a1 ? atof(a1) : 0; out.printf("ok stream %g Hz\n", serialStreamHz); }
  else if (is("rate") && a1) {
    float hz = atof(a1);
    telemetryHz = hz < 0.5f ? 0.5f : (hz > 20 ? 20 : hz);
    out.printf("ok rate %g Hz\n", telemetryHz);
  }
  else if (is("help", "?"))     { printHelp(out); }
  else out.printf("unknown command \"%s\" (help)\n", cmd);
}

// ---------------- ESP-NOW (glove) ----------------
// Only the five motion words are taken from the air: anything else (a "set" or "defaults") is ignored.
static void onGlove(const esp_now_recv_info_t *info, const uint8_t *data, int len) {
  CmdWord w = cmdWordFromMsg(data, len);
  if (w == WORD_NONE) return;
  bool anyMac = true;
  for (int i = 0; i < 6; i++) if (gloveMac[i]) anyMac = false;
  if (!anyMac && memcmp(info->src_addr, gloveMac, 6) != 0) return;

  lastGloveMs = millis();
  gloveSeen = true;
  // act once per gesture, after GLOVE_CONFIRM packets in a row (flicker at the glove's 25 deg edges)
  if (w == gloveCand) { if (gloveCandN < 255) gloveCandN++; }
  else { gloveCand = w; gloveCandN = 1; }
  if (gloveCandN != GLOVE_CONFIRM || w == gloveCur) return;
  gloveCur = w;

  bool hold = P.gloveHold > 0.5f;
  if (w == WORD_STOP) {                     // hand level
    if (hold && gloveMoving) post(CMD_STOP, SRC_GLOVE);
    gloveMoving = false;
    return;
  }
  post(WORD_CMD[w], SRC_GLOVE);
  gloveMoving = hold;
}

// gloveHold: a glove motion stops when its packets stop (glove off, out of range)
static void gloveLoop() {
  uint32_t last = lastGloveMs;              // read before millis(): the callback may update it meanwhile
  if (gloveMoving && millis() - last > GLOVE_TIMEOUT_MS) {
    gloveMoving = false;
    post(CMD_STOP, SRC_GLOVE);
  }
}

// ---------------- web page ----------------
static const char PAGE[] PROGMEM = R"HTML(<!DOCTYPE html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Denge Robotu</title>
<style>body{font:15px system-ui,sans-serif;margin:16px;max-width:520px}h1{font-size:20px}
table{border-collapse:collapse;width:100%}td{padding:3px 6px;border-bottom:1px solid #ddd}td:first-child{color:#666;width:40%}
.b{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;margin:14px 0}button{font-size:16px;padding:14px 0;border-radius:8px;border:1px solid #888;background:#f4f4f4}
#stop{background:#e33;color:#fff;border-color:#b00}.on{color:#080;font-weight:600}</style></head><body>
<h1>Denge Robotu v2</h1><table id="t"></table>
<div class="b"><span></span><button onclick="c('FORWARD')">&#9650; 0.5 m</button><span></span>
<button onclick="c('LEFT')">&#9664; 90&deg;</button><button id="stop" onclick="c('STOP')">STOP</button><button onclick="c('RIGHT')">90&deg; &#9654;</button>
<span></span><button onclick="c('BACKWARD')">&#9660; 0.5 m</button><span></span>
<button onclick="c('DOCK')">Dock</button><button onclick="c('UNDOCK')">Undock</button><button onclick="c('reset')">Reset odo</button>
<span></span><button onclick="c('cal')">Calibrate</button><button onclick="c('dirtest')">Wheel test</button></div>
<script>
const rows=[['state','State'],['motion','Motion'],['tilt','Tilt (deg)'],['vbat','Battery (V)'],['batt','Battery (%)'],
['charging','Charging'],['dock','Docking'],['dist','Distance (m)'],['speed','Speed (m/s)'],['yaw','Heading (deg)'],['ir','IR left/right'],['cmd','Last command'],['cmd_src','From'],['cal','Calibration']];
function c(x){fetch('/cmd?c='+encodeURIComponent(x))}
async function u(){try{const s=await (await fetch('/status')).json();
document.getElementById('t').innerHTML=rows.map(r=>{let v=s[r[0]];if(typeof v=='number')v=+v.toFixed(2);
if(r[0]=='charging')v=v?'<span class=on>YES</span>':'no';return '<tr><td>'+r[1]+'</td><td>'+v+'</td></tr>'}).join('')}catch(e){}}
setInterval(u,500);u();
</script></body></html>)HTML";

static void webStatus() {
  Telemetry t; controlSnapshot(t);
  char buf[640];
  telemetryJson(buf, sizeof(buf), t);
  web.send(200, "application/json", buf);
}

static void webCmd() {
  BufPrint out;
  runCommand(web.arg("c").c_str(), out, SRC_WEB);
  web.send(200, "text/plain", out.s);
}

// ---------------- setup / loop ----------------
void commsBegin() {
  static const char *RESET_NAMES[] = {"unknown", "power_on", "pin", "software", "panic", "int_wdt", "task_wdt",
                                      "wdt", "deep_sleep", "brownout", "sdio"};
  esp_reset_reason_t rr = esp_reset_reason();
  bootReason = (unsigned)rr < sizeof(RESET_NAMES) / sizeof(RESET_NAMES[0]) ? RESET_NAMES[rr] : "?";

  WiFi.mode(WIFI_AP);
  WiFi.setSleep(false);
  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_WIFI_SOFTAP);   // from eFuse: valid before the AP is up (softAPmacAddress gives zeros here)
  char ssid[32];
  snprintf(ssid, sizeof(ssid), "%s-%02X%02X", WIFI_SSID_PREFIX, mac[4], mac[5]);
  WiFi.softAP(ssid, WIFI_PASS, WIFI_CHANNEL);
  // Full power (19.5 dBm) draws ~300 mA spikes while sending: together with a motor start that can
  // pull the 3V3 rail into a brownout reset, and the phone loses the AP. The phone is a few metres away.
  WiFi.setTxPower(WIFI_TX_POWER);
  Serial.printf("Wi-Fi AP \"%s\" (password %s), channel %d, IP %s, UDP port %d\n",
                ssid, WIFI_PASS, WIFI_CHANNEL, WiFi.softAPIP().toString().c_str(), UDP_PORT);
  Serial.printf("Glove: ESP-NOW to %02X:%02X:%02X:%02X:%02X:%02X (or broadcast) on channel %d\n",
                mac[0], mac[1], mac[2], mac[3], mac[4], mac[5], WIFI_CHANNEL);

  if (esp_now_init() == ESP_OK) esp_now_register_recv_cb(onGlove);
  else Serial.println("ESP-NOW init failed: no glove link");

  udp.begin(UDP_PORT);
  web.on("/", []() { web.send_P(200, "text/html", PAGE); });
  web.on("/status", webStatus);
  web.on("/cmd", webCmd);
  web.begin();
  Serial.println("Type \"help\" for commands.");
}

static void udpLoop() {
  int n = udp.parsePacket();
  while (n > 0) {
    char buf[96];
    int len = udp.read(buf, sizeof(buf) - 1);
    buf[len > 0 ? len : 0] = 0;
    IPAddress ip = udp.remoteIP();
    uint16_t port = udp.remotePort();

    // register / refresh this client (oldest slot is reused when full)
    int slot = -1, oldest = 0;
    for (int i = 0; i < 4; i++) {
      if (clients[i].used && clients[i].ip == ip && clients[i].port == port) { slot = i; break; }
      if (!clients[i].used) { if (slot < 0) slot = i; }
      else if (clients[i].lastMs < clients[oldest].lastMs) oldest = i;
    }
    if (slot < 0) slot = oldest;
    clients[slot] = {ip, port, millis(), true};

    BufPrint out;
    runCommand(buf, out, SRC_UDP);
    if (out.s.length()) {
      udp.beginPacket(ip, port);
      udp.print(out.s);
      udp.endPacket();
    }
    n = udp.parsePacket();
  }

  uint32_t now = millis();
  if (now - lastTelemetryMs >= (uint32_t)(1000.0f / telemetryHz)) {
    lastTelemetryMs = now;
    bool any = false;
    for (auto &c : clients) {
      if (c.used && now - c.lastMs > CLIENT_TIMEOUT_MS) c.used = false;
      any |= c.used;
    }
    if (!any) return;
    Telemetry t; controlSnapshot(t);
    char buf[640];
    size_t len = telemetryJson(buf, sizeof(buf), t);
    telemetrySeq++;
    for (auto &c : clients) {
      if (!c.used) continue;
      udp.beginPacket(c.ip, c.port);
      udp.write((const uint8_t *)buf, len);
      udp.endPacket();
    }
  }
}

static void serialLoop() {
  while (Serial.available()) {
    char ch = Serial.read();
    if (ch == '\n' || ch == '\r') {
      if (serialLen) { serialLine[serialLen] = 0; runCommand(serialLine, Serial, SRC_SERIAL); serialLen = 0; }
    } else if (serialLen < sizeof(serialLine) - 1) {
      serialLine[serialLen++] = ch;
    }
  }
  if (serialStreamHz > 0 && millis() - lastSerialStreamMs >= (uint32_t)(1000.0f / serialStreamHz)) {
    lastSerialStreamMs = millis();
    Telemetry t; controlSnapshot(t);
    char buf[640];
    telemetryJson(buf, sizeof(buf), t);
    Serial.println(buf);
    controlResetLoopStats();
  }
}

// a result that arrives after the command's reply: on serial and to every app client
static void notify(const char *msg) {
  Serial.println(msg);
  for (auto &c : clients) {
    if (!c.used) continue;
    udp.beginPacket(c.ip, c.port);
    udp.print(msg);
    udp.endPacket();
  }
}

// "cal" finishes in the control task a few seconds after the command: save and report it here.
static void calLoop() {
  if (!calPending) return;
  Telemetry t; controlSnapshot(t);
  if (t.calCount == calCountAtStart) return;
  calPending = false;
  char msg[160];
  switch (t.cal) {
    case CAL_OK:
    case CAL_TRIM_ONLY: {
      bool saved = paramsSave();
      snprintf(msg, sizeof(msg), "cal %s: imuOffset = %.2f deg (this pose now reads 0), trim = 0%s%s",
               t.cal == CAL_OK ? "ok" : "done", P.imuOffset,
               t.cal == CAL_OK ? ", gyro bias updated" : ", gyro kept its old bias (not still enough)",
               saved ? ", saved" : ", SAVE FAILED");
      break;
    }
    case CAL_MOVED:   snprintf(msg, sizeof(msg), "cal failed: the robot moved. Hold it steadier and send cal again"); break;
    case CAL_TIMEOUT:
      snprintf(msg, sizeof(msg), "cal failed: not upright and still within 20 s (IMU reads %.1f deg, needs -35..35;"
               " if upright reads that, check the IMU axes)", t.accPitchRaw);
      break;
    default:          snprintf(msg, sizeof(msg), "cal: %s", calName(t.cal)); break;
  }
  notify(msg);
}

// what one wheel's "dirtest" count means, and the "set" that fixes it
static void wheelVerdict(Print &out, const char *side, int32_t d, const char *mName, float mSign,
                         const char *eName, float eSign) {
  float mFlip = mSign < 0 ? 1 : -1, eFlip = eSign < 0 ? 1 : -1;
  out.printf("dirtest %s: encoder %+ld. Did the %s wheel turn FORWARD (the way that drives the robot forward)?\n",
             side, (long)d, side);
  if (labs(d) < 20)
    out.printf("  no counts: the wheel did not turn (motor wires, STBY, battery) or the encoder is not read"
               " (wires, 10k pull-ups on GPIO 34-39)\n");
  else if (d > 0)
    out.printf("  yes -> %s is OK    no, backward -> set %s %g  and  set %s %g\n", side, mName, mFlip, eName, eFlip);
  else
    out.printf("  yes -> set %s %g    no, backward -> set %s %g\n", eName, eFlip, mName, mFlip);
}

// "dirtest" finishes in the control task ~2 s after the command: report it like "cal"
static void dirLoop() {
  if (!dirPending) return;
  Telemetry t; controlSnapshot(t);
  if (t.dirCount == dirCountAtStart) return;
  dirPending = false;
  BufPrint out;
  wheelVerdict(out, "left", t.dirL, "motorL", P.motorL, "encL", P.encL);
  wheelVerdict(out, "right", t.dirR, "motorR", P.motorR, "encR", P.encR);
  out.print("After any set: save, then dirtest again until both are OK.");
  notify(out.s.c_str());
}

void commsLoop() {
  serialLoop();
  gloveLoop();
  calLoop();
  dirLoop();
  udpLoop();
  web.handleClient();
}
