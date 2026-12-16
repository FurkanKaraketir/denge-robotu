// Denge Robotu v2 - balance control, motion commands and the docking sequence.
//
// Controller (cascade):
//   outer:  pitch target = trim + clamp(kpV*(vRef - v) + kiV*integral + kpX*(xRef - x), +-tiltMax)
//   inner:  u = kpA*(pitch - target) + kdA*pitchRate + kiA*integral + kffV*v   (u > 0 drives forward)
//   steer:  ut = kpR*(rRef - yawRate) + kiR*integral,  rRef = profile + kpPsi*(psiRef - yaw)
//   wheels: left = u - ut, right = u + ut                                     (yaw + = left)
//
// Docking: SEARCH (turn on the spot until a receiver sees the beacon) -> APPROACH (steer on the
// left/right frame counts, slow forward) -> contact (dock contact voltage, or the wheels stall
// against the pins) -> BACKOFF a few mm -> TIP (lean a little forward, then brake the wheels so the
// robot tips onto the pins, about 10 deg) -> SETTLE -> DOCKED (motors braked). If no charge
// voltage appears, UNDOCK and try again.
#include "control.h"
#include "config.h"
#include "hw.h"
#include "params.h"

static QueueHandle_t cmdQ = nullptr;
static portMUX_TYPE telMux = portMUX_INITIALIZER_UNLOCKED;
static Telemetry tel;

// ---------------- estimator ----------------
static float pitch = 0, accPitch = 0, pitchRate = 0, yaw = 0, yawRate = 0;
static float accPitchRaw = 0;            // accelerometer pitch before P.imuOffset ("cal" measures this)

static float rawPitch(const ImuSample &s) { return atan2f(-s.fwd, s.up) * RAD_TO_DEG; }
static float xL = 0, xR = 0, x = 0, v = 0, vLf = 0, vRf = 0, dist = 0;
static int32_t encPrevL = 0, encPrevR = 0;
static float vbat = 0, vdock = 0;
static bool dockSense = false;
static uint8_t irL = 0, irR = 0;
static uint32_t imuErrRun = 0, imuErrTotal = 0;
static uint32_t loopUsMax = 0;

// ---------------- controller ----------------
static float xRef = 0, vRef = 0, psiRef = 0, rRef = 0, thetaRef = 0;
static bool posHold = true;
static float iV = 0, iA = 0, iR = 0;
static float uL = 0, uR = 0;

struct Trap {          // trapezoidal motion profile over a distance d (always >= 0)
  bool active = false;
  float d = 0, a = 1, vpk = 0, ta = 0, tc = 0, T = 0, t = 0;
  void start(float dist, float vmax, float acc) {
    d = fabsf(dist); a = acc > 0.01f ? acc : 0.01f;
    if (vmax < 0.001f) vmax = 0.001f;
    if (d * a < vmax * vmax) { vpk = sqrtf(d * a); ta = vpk / a; tc = 0; }
    else { vpk = vmax; ta = vmax / a; tc = (d - vmax * ta) / vmax; }
    T = 2 * ta + tc; t = 0; active = d > 0;
  }
  float pos() const {
    if (t <= 0) return 0;
    if (t < ta) return 0.5f * a * t * t;
    if (t < ta + tc) return 0.5f * a * ta * ta + vpk * (t - ta);
    if (t < T) { float r = T - t; return d - 0.5f * a * r * r; }
    return d;
  }
  float vel() const {
    if (t <= 0 || t >= T) return 0;
    if (t < ta) return a * t;
    if (t < ta + tc) return vpk;
    return a * (T - t);
  }
};
static Trap lin, rot;
static float lin0 = 0, rot0 = 0, rotFF = 0;
static int linSign = 1, rotSign = 1;

// ---------------- state ----------------
static RobotState state = ST_INIT;
static uint32_t stateMs = 0;
static uint32_t heldMs = 0;              // generic "condition held for" timer (ms)
// After a wheel test the robot is usually still held upright with its wheels in the air; it must not start
// balancing there. Auto-start stays off until it has been tilted past REARM_DEG (laid down) once.
static bool autoStart = true;
static const float REARM_DEG = 30.0f;
static DockResult dockResult = DOCK_NONE;
static uint8_t dockRetries = 0;
static bool retryAfterUndock = false;
static bool undockMoving = false;
static int8_t lastSeenSide = 1;          // +1 beacon last seen on the left, -1 right
static uint32_t lastSeenMs = 0;
static float searchYaw0 = 0;
static float steerErr = 0;
static float xContact = 0;
static float tipFrom = 0;
static uint32_t dockedMs = 0;
static bool everCharged = false;
static uint32_t redockAtMs = 0;          // >0: start docking again at this time
static float autoDockS = 0;
static CmdType lastCmd = CMD_NONE;
static CmdSource lastSrc = SRC_SERIAL;
static uint32_t cmdCount = 0;
static float testU = 0;
static uint8_t testSide = 0;

// "cal": WAIT (upright and still for CAL_STILL_MS) -> GYRO (re-measure bias) -> TILT (average the raw
// accelerometer pitch for CAL_AVG_MS: it becomes imuOffset, and trim goes to 0, so this pose reads 0 deg)
// -> idle, which starts balancing if the robot is still held there
static const uint32_t CAL_WAIT_MS = 20000;
static const uint32_t CAL_STILL_MS = 1000;
static const uint32_t CAL_AVG_MS = 1000;
static const float CAL_UPRIGHT_DEG = 35.0f;   // raw IMU reading allowed at the balance point (mounting tilt)
static uint8_t calPhase = 0;             // 0 wait, 1 gyro, 2 tilt
static bool calGyroOk = false;
static uint16_t calN = 0;
static double calSum = 0, calSq = 0;
static CalResult calResult = CAL_NONE;
static uint16_t calCount = 0;

static void calDone(CalResult r);

// "dirtest": left wheel forward DIR_RUN_MS, pause, right wheel forward DIR_RUN_MS; encoder counts kept
static const uint32_t DIR_RUN_MS = 800;
static const uint32_t DIR_PAUSE_MS = 400;
static const float DIR_U = 0.35f;
static uint8_t dirPhase = 0;             // 0 left, 1 pause, 2 right
static int32_t dirStart = 0, dirL = 0, dirR = 0;
static uint16_t dirCount = 0;

static Print *logOut = nullptr;          // serial, for the rare messages the control task prints itself

static inline float clampf(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

static void enter(RobotState s) {
  state = s;
  stateMs = millis();
  heldMs = 0;
}

static uint32_t inState() { return millis() - stateMs; }

static bool isBalancing(RobotState s) {
  return s == ST_BALANCE || s == ST_DOCK_SEARCH || s == ST_DOCK_APPROACH || s == ST_DOCK_BACKOFF ||
         s == ST_DOCK_TIP || s == ST_UNDOCK;
}

static bool isDocking(RobotState s) {
  return s == ST_DOCK_SEARCH || s == ST_DOCK_APPROACH || s == ST_DOCK_BACKOFF || s == ST_DOCK_TIP ||
         s == ST_DOCK_SETTLE;
}

// ---------------- helpers ----------------
static void beginBalance() {
  xRef = x; psiRef = yaw; vRef = 0; rRef = 0; posHold = true;
  iV = iA = iR = 0;
  lin.active = rot.active = false;
  undockMoving = false;
  motorsSetMode(MOTOR_DRIVE);
}

static void holdHere(bool soft) {
  lin.active = rot.active = false;
  vRef = 0; rotFF = 0;
  posHold = true;
  float a = P.moveA > 0.05f ? P.moveA : 0.05f;
  xRef = soft ? x + v * fabsf(v) / (2 * a) : x;
  psiRef = yaw;
}

static void startMove(float d) {
  if (!posHold) { xRef = x; posHold = true; }
  lin0 = xRef;
  linSign = d >= 0 ? 1 : -1;
  lin.start(d, P.moveV, P.moveA);
}

static void startTurn(float deg) {
  rot0 = psiRef;
  rotSign = deg >= 0 ? 1 : -1;
  rot.start(deg, P.turnRate, P.turnAcc);
}

static void startDock() {
  lin.active = rot.active = false;
  dockResult = DOCK_RUNNING;
  redockAtMs = 0;
  lastSeenMs = millis();
  if (irL + irR > 0) {
    posHold = false; vRef = 0; steerErr = 0;
    enter(ST_DOCK_APPROACH);
  } else {
    holdHere(false);
    searchYaw0 = yaw;
    enter(ST_DOCK_SEARCH);
  }
}

static void cancelDock() {
  if (isDocking(state) || state == ST_UNDOCK) dockResult = DOCK_NONE;
  retryAfterUndock = false;
  redockAtMs = 0;
}

static void dockFailed(DockResult r) {
  dockResult = r;
  retryAfterUndock = false;
  holdHere(true);
  enter(ST_BALANCE);
}

// motor command shaping: battery compensation, friction deadband, PWM cap
static float shape(float u) {
  if (fabsf(u) < 1e-4f) return 0;
  float comp = (vbat > 9.0f && vbat < 13.5f) ? 11.1f / vbat : 1.0f;
  float m = fabsf(u) * comp;
  // Friction (stiction) compensation: any real command gets at least "deadband", so the N20 gearbox
  // breaks loose instead of holding the robot still. Ramped in over the first 0.02 so the wheels do not
  // buzz between +deadband and -deadband while standing.
  const float RAMP = 0.02f;
  m = m < RAMP ? P.deadband * (m / RAMP) : P.deadband + (m - RAMP) * (1 - P.deadband);
  if (m > 1) m = 1;
  return copysignf(m * P.pwmMax, u);
}

// one balance-controller step. useOuter = false: pitch target is thetaOverride.
static void balanceControl(float dt, bool useOuter, float thetaOverride) {
  if (useOuter) {
    float ev = vRef - v;
    iV = clampf(iV + P.kiV * ev * dt, -P.tiltMax, P.tiltMax);
    float ex = posHold ? clampf(xRef - x, -0.3f, 0.3f) : 0;
    thetaRef = P.trim + clampf(P.kpV * ev + iV + P.kpX * ex, -P.tiltMax, P.tiltMax);
  } else {
    thetaRef = thetaOverride;
  }
  float ea = pitch - thetaRef;
  iA = clampf(iA + P.kiA * ea * dt, -0.3f, 0.3f);
  // Back-EMF compensation: rolling at speed v takes a steady motor command of about v / (top speed).
  // It uses the MEASURED speed, not vRef: a vRef term pushes the wheels forward at the very moment the
  // robot must first roll back a little to lean forward, cancels that lean and the robot never sets off.
  float u = clampf(P.kpA * ea + P.kdA * pitchRate + iA + P.kffV * v, -1, 1);

  float er = rRef - yawRate;
  // Steering feed-forward: turning at rRef needs the wheels to differ by rRef * track / 2 (m/s each side).
  float ffR = P.kffV * rRef * DEG_TO_RAD * TRACK_M * 0.5f;
  // Balance has strict priority: steering only gets what is left below full PWM on BOTH wheels.
  // (It used to get at least 0.15 even when u was near 1, which saturated one wheel during a turn,
  // took balance authority away and could tip the robot over.)
  float room = 1 - fabsf(u);
  if (room < 0) room = 0;
  float utRaw = P.kpR * er + iR + ffR;
  bool sat = fabsf(utRaw) >= room;
  if (!sat || (utRaw > 0) != (er > 0))              // anti-windup: no integrating into the limit
    iR = clampf(iR + P.kiR * er * dt, -0.3f, 0.3f);
  float ut = clampf(P.kpR * er + iR + ffR, -room, room);

  uL = u - ut;
  uR = u + ut;
  motorsWrite(shape(uL), shape(uR));
}

static int battPercent(float v) {
  if (v < 1.0f) return -1;
  static const float cell[] = {3.30f, 3.60f, 3.70f, 3.75f, 3.80f, 3.85f, 3.95f, 4.05f, 4.20f};
  static const float pct[]  = {0,     10,    25,    40,    55,    65,    80,    90,    100};
  float c = v / 3.0f;
  if (c <= cell[0]) return 0;
  for (int i = 1; i < 9; i++)
    if (c <= cell[i]) return (int)(pct[i - 1] + (pct[i] - pct[i - 1]) * (c - cell[i - 1]) / (cell[i] - cell[i - 1]) + 0.5f);
  return 100;
}

// ---------------- commands ----------------
static void handleCommand(const Command &c) {
  lastCmd = c.type;
  lastSrc = c.src;
  cmdCount++;
  autoDockS = 0;
  bool bal = isBalancing(state);

  float d = 0, deg = 0;
  switch (c.type) {
    case CMD_FORWARD:  d = P.moveDist; break;
    case CMD_BACKWARD: d = -P.moveDist; break;
    case CMD_MOVE:     d = c.a; break;
    case CMD_LEFT:     deg = P.turnAngle; break;
    case CMD_RIGHT:    deg = -P.turnAngle; break;
    case CMD_TURN:     deg = c.a; break;
    default: break;
  }

  switch (c.type) {
    case CMD_STOP:
      if (bal) { cancelDock(); holdHere(true); enter(ST_BALANCE); }
      break;

    case CMD_FORWARD: case CMD_BACKWARD: case CMD_MOVE:
      if (state == ST_DOCKED && d < 0) { retryAfterUndock = false; enter(ST_UNDOCK); break; }
      if (!bal || d == 0) break;
      if (state != ST_BALANCE) { cancelDock(); holdHere(true); enter(ST_BALANCE); }
      startMove(d);
      break;

    case CMD_LEFT: case CMD_RIGHT: case CMD_TURN:
      if (!bal || deg == 0) break;
      if (state != ST_BALANCE) { cancelDock(); holdHere(true); enter(ST_BALANCE); }
      startTurn(deg);
      break;

    case CMD_DOCK:
      if (bal && state != ST_UNDOCK) { dockRetries = 0; startDock(); }
      break;

    case CMD_UNDOCK:
      if (state == ST_DOCKED) { retryAfterUndock = false; enter(ST_UNDOCK); }
      break;

    case CMD_RESET_ODO:
      dist = 0;
      break;

    case CMD_TEST_MOTOR:
      if (state == ST_IDLE || state == ST_FALLEN || state == ST_BALANCE) {
        testU = clampf(c.a, -1, 1);
        testSide = c.b > 0.5f ? 1 : 0;
        motorsSetMode(MOTOR_DRIVE);
        enter(ST_TEST);
      }
      break;

    case CMD_CALIBRATE:
      if (state == ST_IDLE || state == ST_FALLEN) {
        motorsSetMode(MOTOR_OFF);
        calPhase = 0; calGyroOk = false; calN = 0; calSum = calSq = 0;
        calResult = CAL_RUNNING;
        enter(ST_CAL);
      }
      break;

    case CMD_DIRTEST:
      if (state == ST_IDLE || state == ST_FALLEN || state == ST_BALANCE) {   // balance: held up, wheels in the air
        int32_t l, r;
        encodersRead(l, r);
        dirPhase = 0; dirStart = l; dirL = dirR = 0;
        motorsSetMode(MOTOR_DRIVE);
        enter(ST_DIRTEST);
      }
      break;

    default: break;
  }
}

// ---------------- estimator step ----------------
static uint16_t tick = 0;

static void estimate(float dt) {
  ImuSample s;
  if (imuRead(s)) {
    imuErrRun = 0;
    accPitchRaw = rawPitch(s);
    accPitch = accPitchRaw - P.imuOffset;
    pitchRate = s.pitchRate;
    // an IMU mounted tilted by imuOffset sees only cos(offset) of the turn rate on its Z gyro
    yawRate = s.yawRate / cosf(clampf(P.imuOffset, -40, 40) * DEG_TO_RAD);
    float g = sqrtf(s.fwd * s.fwd + s.up * s.up);
    float k = COMP_TAU_S / (COMP_TAU_S + dt);
    if (g > 0.7f && g < 1.3f) pitch = k * (pitch + pitchRate * dt) + (1 - k) * accPitch;
    else pitch += pitchRate * dt;                  // big shock: trust the gyro only
    yaw += yawRate * dt;
  } else {
    imuErrRun++;
    imuErrTotal++;
  }

  static float encSignL = 0, encSignR = 0;
  if (P.encL != encSignL || P.encR != encSignR) {   // a sign was just changed with "set": no jump in x
    encSignL = P.encL; encSignR = P.encR;
    encodersRead(encPrevL, encPrevR);
  }
  int32_t cl, cr;
  encodersRead(cl, cr);
  float dl = (cl - encPrevL) / COUNTS_PER_M;
  float dr = (cr - encPrevR) / COUNTS_PER_M;
  encPrevL = cl; encPrevR = cr;
  xL += dl; xR += dr;
  float alpha = dt / (0.03f + dt);
  vLf += alpha * (dl / dt - vLf);
  vRf += alpha * (dr / dt - vRf);
  x = 0.5f * (xL + xR);
  v = 0.5f * (vLf + vRf);
  dist += fabsf(0.5f * (dl + dr));

  tick++;
  if (tick % 10 == 0) {                           // 20 Hz
    irTick();
    irHits(irL, irR);
  } else if (tick % 10 == 5) {
    float vb = readVbat();
    vbat = vbat < 1 ? vb : vbat + 0.1f * (vb - vbat);
    vdock = readDockVolts();
    if (!dockSense && vdock > DOCK_SENSE_ON_V) dockSense = true;
    else if (dockSense && vdock < DOCK_SENSE_OFF_V) dockSense = false;
  }
}

// ---------------- LEDs ----------------
static void leds() {
  uint32_t t = millis();
  bool on;
  switch (state) {
    case ST_IDLE:    on = (t % 1000) < 100; break;                 // short blink: hold me upright
    case ST_BALANCE: on = !(vbat > 1 && vbat < VBAT_LOW_V && (t % 2000) < 200); break;
    case ST_FALLEN: case ST_FAULT: on = (t % 200) < 100; break;
    case ST_DOCKED:  on = false; break;
    default:         on = (t % 250) < 125; break;                  // docking / undocking / test
  }
  digitalWrite(PIN_LED_STATUS, on);
#if PIN_LED_DOCK >= 0
  digitalWrite(PIN_LED_DOCK, dockSense);
#endif
}

// ---------------- state machine ----------------
static Motion motionNow() {
  switch (state) {
    case ST_INIT: case ST_IDLE: case ST_TEST: case ST_CAL: case ST_DIRTEST: return M_IDLE;
    case ST_FALLEN: case ST_FAULT: return M_FALLEN;
    case ST_DOCKED: return M_DOCKED;
    case ST_UNDOCK: return M_UNDOCKING;
    case ST_BALANCE: break;
    default: return M_DOCKING;
  }
  if (fabsf(pitch - thetaRef) > 5.0f) return M_RECOVERING;
  if (rot.active) return rotSign > 0 ? M_LEFT : M_RIGHT;
  if (lin.active) return linSign > 0 ? M_FORWARD : M_BACKWARD;
  if (fabsf(yawRate) > 25.0f) return yawRate > 0 ? M_LEFT : M_RIGHT;
  if (fabsf(v) > 0.05f) return v > 0 ? M_FORWARD : M_BACKWARD;
  return M_STATIC;
}

static void step(float dt) {
  estimate(dt);

  Command c;
  while (cmdQ && xQueueReceive(cmdQ, &c, 0) == pdTRUE) handleCommand(c);

  uint32_t dtMs = (uint32_t)(dt * 1000 + 0.5f);

  // IMU failure -> everything off
  if (imuErrRun > 20 && state != ST_FAULT) { motorsSetMode(MOTOR_OFF); enter(ST_FAULT); }

  // fall detection for every state that drives the wheels
  if (isBalancing(state) && fabsf(pitch) > FALL_ANGLE_DEG) {
    motorsSetMode(MOTOR_OFF);
    if (isDocking(state)) dockResult = DOCK_MISSED;
    enter(ST_FALLEN);
  }

  switch (state) {
    case ST_INIT:
      enter(ST_IDLE);
      break;

    case ST_IDLE:
      if (motorsMode() != MOTOR_OFF) motorsSetMode(MOTOR_OFF);
      uL = uR = 0;
      if (!autoStart && fabsf(pitch - P.trim) > REARM_DEG) autoStart = true;
      if (autoStart && fabsf(pitch - P.trim) < START_ANGLE_DEG && fabsf(pitchRate) < 30) {
        heldMs += dtMs;
        if (heldMs >= START_HOLD_MS) { beginBalance(); enter(ST_BALANCE); }
      } else if (dockSense && pitch > DOCK_LEAN_MIN_DEG && pitch < DOCK_LEAN_MAX_DEG && fabsf(pitchRate) < 5) {
        heldMs += dtMs;                       // powered up while resting on the dock
        if (heldMs >= 1000) {
          motorsSetMode(MOTOR_BRAKE);
          dockedMs = millis(); everCharged = true; dockResult = DOCK_OK;
          enter(ST_DOCKED);
        }
      } else {
        heldMs = 0;
      }
      break;

    case ST_BALANCE: {
      if (lin.active) {
        lin.t += dt;
        xRef = lin0 + linSign * lin.pos();
        vRef = linSign * lin.vel();
        if (lin.t >= lin.T) { lin.active = false; vRef = 0; }
      }
      if (rot.active) {
        rot.t += dt;
        psiRef = rot0 + rotSign * rot.pos();
        rotFF = rotSign * rot.vel();
        if (rot.t >= rot.T) { rot.active = false; rotFF = 0; }
      }
      rRef = rotFF + P.kpPsi * (psiRef - yaw);
      balanceControl(dt, true, 0);

      if (undockMoving && !lin.active) {
        undockMoving = false;
        if (retryAfterUndock) { retryAfterUndock = false; redockAtMs = millis() + 1500; }
      }
      if (redockAtMs && (int32_t)(millis() - redockAtMs) >= 0) startDock();

      // optional: dock by itself after standing still with the beacon in view
      if (P.autoDock > 0 && !lin.active && !rot.active && irL + irR >= 2 && dockResult != DOCK_OK) {
        autoDockS += dt;
        if (autoDockS >= P.autoDock) { autoDockS = 0; dockRetries = 0; startDock(); }
      } else {
        autoDockS = 0;
      }
      break;
    }

    case ST_DOCK_SEARCH:
      posHold = true;
      rRef = lastSeenSide * P.searchRate;
      psiRef = yaw;
      balanceControl(dt, true, 0);
      if (irL + irR >= 2) { posHold = false; vRef = 0; steerErr = 0; lastSeenMs = millis(); enter(ST_DOCK_APPROACH); }
      else if (fabsf(yaw - searchYaw0) > 400) dockFailed(DOCK_NO_BEACON);
      break;

    case ST_DOCK_APPROACH: {
      uint8_t total = irL + irR;
      float vTarget;
      if (total > 0) {
        lastSeenMs = millis();
        steerErr = ((float)irR - (float)irL) / total;     // + = beacon on the right
        if (irL > irR) lastSeenSide = 1; else if (irR > irL) lastSeenSide = -1;
        vTarget = P.dockV * (1 - 0.7f * fabsf(steerErr));
      } else {
        vTarget = 0;
        if (millis() - lastSeenMs > 1200) {               // lost it: look again
          holdHere(true); searchYaw0 = yaw; enter(ST_DOCK_SEARCH);
          break;
        }
      }
      float dv = 0.2f * dt;                                // 0.2 m/s^2 ramp
      vRef += clampf(vTarget - vRef, -dv, dv);
      rRef = -P.dockSteer * steerErr;
      psiRef = yaw;
      posHold = false;
      balanceControl(dt, true, 0);

      // contact: charger voltage on the plates, or the wheels stall against the pins
      bool contact = dockSense;
      if (inState() > 1500 && vRef > 0.5f * P.dockV && v < 0.25f * vRef) heldMs += dtMs; else heldMs = 0;
      if (heldMs > 400) contact = true;
      if (contact) {
        xContact = x;
        posHold = true; vRef = 0; iV = 0;
        xRef = xContact - P.dockBackoff;
        psiRef = yaw;
        enter(ST_DOCK_BACKOFF);
      } else if (inState() > 60000) {
        dockFailed(DOCK_TIMEOUT);
      }
      break;
    }

    case ST_DOCK_BACKOFF:
      rRef = P.kpPsi * (psiRef - yaw);
      balanceControl(dt, true, 0);
      if (fabsf(x - xRef) < 0.004f && fabsf(v) < 0.02f) heldMs += dtMs; else heldMs = 0;
      if (heldMs > 400 || inState() > 3000) { tipFrom = thetaRef; enter(ST_DOCK_TIP); }
      break;

    case ST_DOCK_TIP: {
      float target = P.trim + P.dockTip;
      float k = clampf(inState() / 250.0f, 0, 1);
      rRef = P.kpPsi * (psiRef - yaw);
      balanceControl(dt, false, tipFrom + k * (target - tipFrom));
      if (pitch >= P.trim + 0.8f * P.dockTip) {            // leaning forward: brake and let it tip onto the pins
        motorsSetMode(MOTOR_BRAKE);
        uL = uR = 0;
        enter(ST_DOCK_SETTLE);
      } else if (inState() > 1500) {
        dockFailed(DOCK_MISSED);
      }
      break;
    }

    case ST_DOCK_SETTLE:
      if (pitch > DOCK_LEAN_MAX_DEG + 4) {                 // nothing caught it: catch ourselves
        beginBalance(); enter(ST_BALANCE);
        dockResult = DOCK_MISSED;
        if (dockRetries < DOCK_MAX_RETRIES) { dockRetries++; redockAtMs = millis() + 2000; }
        break;
      }
      if (inState() > 1200) {
        if (pitch > DOCK_LEAN_MIN_DEG && pitch < DOCK_LEAN_MAX_DEG && fabsf(pitchRate) < 10) {
          dockedMs = millis(); everCharged = false; dockResult = DOCK_OK;
          enter(ST_DOCKED);
        } else if (inState() > 3000) {
          motorsSetMode(MOTOR_OFF); dockResult = DOCK_MISSED; enter(ST_IDLE);
        }
      }
      break;

    case ST_DOCKED:
      uL = uR = 0;
      if (motorsMode() != MOTOR_BRAKE) motorsSetMode(MOTOR_BRAKE);
      if (dockSense) everCharged = true;
#if DOCK_SENSE_FITTED
      if (!everCharged && millis() - dockedMs > DOCK_CHARGE_TIMEOUT_MS) {
        if (dockRetries < DOCK_MAX_RETRIES) { dockRetries++; retryAfterUndock = true; enter(ST_UNDOCK); break; }
        dockResult = DOCK_NO_CHARGE;
      }
#endif
      // pulled off the dock (picked up, or pushed upright): stop holding the wheels
      if (pitch < 3.0f || pitch > DOCK_LEAN_MAX_DEG + 4) {
        heldMs += dtMs;
        if (heldMs > 300) { motorsSetMode(MOTOR_OFF); dockResult = DOCK_NONE; enter(ST_IDLE); }
      } else {
        heldMs = 0;
      }
      break;

    case ST_UNDOCK:
      if (motorsMode() != MOTOR_DRIVE) beginBalance();      // first step out of DOCKED
      rRef = P.kpPsi * (psiRef - yaw);
      balanceControl(dt, true, 0);
      if (fabsf(pitch - P.trim) < 3.0f) heldMs += dtMs; else heldMs = 0;
      if (heldMs > 500) {
        holdHere(false);
        startMove(-UNDOCK_DIST_M);
        undockMoving = true;
        if (!retryAfterUndock) dockResult = DOCK_NONE;
        enter(ST_BALANCE);
      } else if (inState() > 4000) {
        motorsSetMode(MOTOR_OFF); enter(ST_FALLEN);
      }
      break;

    case ST_FALLEN:
      uL = uR = 0;
      if (motorsMode() != MOTOR_OFF) motorsSetMode(MOTOR_OFF);
      if (inState() > 1000 && fabsf(pitch) < 30) enter(ST_IDLE);
      break;

    case ST_FAULT:
      uL = uR = 0;
      if (motorsMode() != MOTOR_OFF) motorsSetMode(MOTOR_OFF);
      if (imuErrRun == 0) {
        heldMs += dtMs;
        if (heldMs > 1000) {                   // IMU back: its gyro bias was never measured (or is stale)
          bool cal = imuCalibrateGyro();
          if (logOut) logOut->println(cal ? "IMU: back, gyro calibrated"
                                          : "IMU: back, but moved during the gyro calibration: send cal");
          loopUsMax = 0;
          enter(ST_IDLE);
        }
      }
      else { heldMs = 0; if (inState() % 1000 < dtMs) imuInit(); }
      break;

    case ST_TEST:
      uL = testSide == 0 ? testU : 0;
      uR = testSide == 1 ? testU : 0;
      motorsWrite(uL * P.pwmMax, uR * P.pwmMax);
      if (inState() > 1000) { motorsSetMode(MOTOR_OFF); uL = uR = 0; autoStart = false; enter(ST_IDLE); }
      break;

    case ST_DIRTEST: {
      int32_t l, r;
      encodersRead(l, r);
      uint32_t ms = inState();
      if (dirPhase == 0) {                                  // left wheel forward
        uL = DIR_U; uR = 0;
        if (ms >= DIR_RUN_MS) { dirL = l - dirStart; uL = 0; dirPhase = 1; }
      } else if (dirPhase == 1) {                           // let it stop
        uL = uR = 0;
        if (ms >= DIR_RUN_MS + DIR_PAUSE_MS) { dirStart = r; dirPhase = 2; }
      } else {                                              // right wheel forward
        uL = 0; uR = DIR_U;
        if (ms >= 2 * DIR_RUN_MS + DIR_PAUSE_MS) {
          dirR = r - dirStart;
          uL = uR = 0;
          motorsSetMode(MOTOR_OFF);
          dirCount++;
          autoStart = false;
          enter(ST_IDLE);
          break;
        }
      }
      motorsWrite(uL * P.pwmMax, uR * P.pwmMax);
      break;
    }

    case ST_CAL: {
      uL = uR = 0;
      if (motorsMode() != MOTOR_OFF) motorsSetMode(MOTOR_OFF);
      bool upright = fabsf(accPitchRaw) < CAL_UPRIGHT_DEG;
      if (calPhase == 0) {                                  // wait until held upright and still
        if (upright && fabsf(pitchRate) < 10.0f) heldMs += dtMs; else heldMs = 0;
        if (heldMs >= CAL_STILL_MS) calPhase = 1;
        else if (inState() > CAL_WAIT_MS) calDone(CAL_TIMEOUT);
      } else if (calPhase == 1) {                           // gyro bias: blocks this task ~1.3 s, motors are off
        calGyroOk = imuCalibrateGyro();
        ImuSample s;
        if (imuRead(s)) { accPitchRaw = rawPitch(s); pitch = accPitch = accPitchRaw - P.imuOffset; }   // restart the filter
        loopUsMax = 0;
        calPhase = 2; heldMs = 0;
      } else {                                              // average the accelerometer tilt
        if (!upright || fabsf(pitchRate) > 20.0f) { calDone(CAL_MOVED); break; }
        calSum += accPitchRaw; calSq += (double)accPitchRaw * accPitchRaw; calN++;
        heldMs += dtMs;
        if (heldMs >= CAL_AVG_MS) {
          double mean = calSum / calN;
          double var = calSq / calN - mean * mean;
          if (var > 1.0) { calDone(CAL_MOVED); break; }     // > 1 deg standard deviation
          P.imuOffset = (float)mean;
          P.trim = 0;
          pitch = accPitch = accPitchRaw - P.imuOffset;
          calDone(calGyroOk ? CAL_OK : CAL_TRIM_ONLY);
        }
      }
      break;
    }
  }

  leds();

  // telemetry snapshot
  portENTER_CRITICAL(&telMux);
  tel.ms = millis();
  tel.state = state;
  tel.motion = motionNow();
  tel.pitch = pitch; tel.accPitch = accPitch; tel.pitchRate = pitchRate; tel.thetaRef = thetaRef;
  tel.yaw = yaw; tel.yawRate = yawRate;
  tel.x = x; tel.speed = v; tel.dist = dist;
  tel.uL = uL; tel.uR = uR;
  tel.vbat = vbat; tel.vdock = vdock; tel.battPct = battPercent(vbat);
  tel.charging = dockSense; tel.docked = state == ST_DOCKED;
  tel.irL = irL; tel.irR = irR;
  tel.dock = dockResult;
  tel.lastCmd = lastCmd; tel.lastSrc = lastSrc; tel.cmdCount = cmdCount;
  tel.loopUsMax = loopUsMax;
  tel.imuErrors = imuErrTotal;
  tel.accPitchRaw = accPitchRaw;
  tel.cal = calResult; tel.calCount = calCount;
  tel.dirL = dirL; tel.dirR = dirR; tel.dirCount = dirCount;
  portEXIT_CRITICAL(&telMux);
}

static void controlTask(void *) {
  const TickType_t period = pdMS_TO_TICKS(1000 / LOOP_HZ);
  TickType_t last = xTaskGetTickCount();
  uint32_t prevUs = micros();
  for (;;) {
    vTaskDelayUntil(&last, period);
    uint32_t t0 = micros();
    float dt = (t0 - prevUs) * 1e-6f;
    prevUs = t0;
    dt = clampf(dt, 0.001f, 0.02f);
    step(dt);
    uint32_t used = micros() - t0;
    if (used > loopUsMax) loopUsMax = used;
  }
}

// ---------------- public ----------------
bool controlStart(Print &log) {
  pinMode(PIN_LED_STATUS, OUTPUT);
#if PIN_LED_DOCK >= 0
  pinMode(PIN_LED_DOCK, OUTPUT);
#endif
  motorsInit();
  encodersInit();
  irInit();
  analogReadResolution(12);
  cmdQ = xQueueCreate(16, sizeof(Command));

  logOut = &log;
  bool ok = false;
  for (int i = 0; i < 5 && !ok; i++) {   // a slow-starting or loosely wired IMU gets a few tries
    ok = imuInit();
    if (!ok) delay(100);
  }
  if (!ok) {
    log.println("IMU: no MPU9250/6500 on I2C (SDA 21, SCL 22). Motors stay off; check its wires,"
                " it is retried every second.");
    state = ST_FAULT; stateMs = millis();
    imuErrRun = 100;
  } else {
    log.printf("IMU: WHO_AM_I 0x%02X. Keep the robot still for the gyro calibration...\n", imuWhoAmI());
    bool cal = false;
    for (int i = 0; i < 10 && !cal; i++) {
      digitalWrite(PIN_LED_STATUS, i & 1);
      cal = imuCalibrateGyro();
      if (!cal) log.println("IMU: moved during calibration, retrying");
    }
    if (!cal) log.println("IMU: calibration failed, gyro bias may be off");
    ImuSample s;
    if (imuRead(s)) { accPitchRaw = rawPitch(s); pitch = accPitch = accPitchRaw - P.imuOffset; }
    state = ST_INIT;
  }
  encodersRead(encPrevL, encPrevR);
  vbat = readVbat();

  BaseType_t r = xTaskCreatePinnedToCore(controlTask, "ctrl", 6144, nullptr, 5, nullptr, 1);
  return ok && r == pdPASS;
}

bool controlPost(const Command &c) {
  return cmdQ && xQueueSend(cmdQ, &c, 0) == pdTRUE;
}

void controlSnapshot(Telemetry &t) {
  portENTER_CRITICAL(&telMux);
  t = tel;
  portEXIT_CRITICAL(&telMux);
}

void controlResetLoopStats() { loopUsMax = 0; }

const char *stateName(RobotState s) {
  static const char *n[] = {"init", "idle", "balance", "dock_search", "dock_approach", "dock_backoff",
                            "dock_tip", "dock_settle", "docked", "undock", "fallen", "fault", "test", "cal", "dirtest"};
  return s <= ST_DIRTEST ? n[s] : "?";
}

const char *calName(CalResult r) {
  switch (r) {
    case CAL_NONE: return "none";
    case CAL_RUNNING: return "running";
    case CAL_OK: return "ok";
    case CAL_TRIM_ONLY: return "trim_only";
    case CAL_MOVED: return "moved";
    case CAL_TIMEOUT: return "timeout";
  }
  return "?";
}

static void calDone(CalResult r) {
  calResult = r;
  calCount++;
  enter(ST_IDLE);
}

const char *motionName(Motion m) {
  static const char *n[] = {"idle", "fallen", "static", "recovering", "forward", "backward", "left", "right",
                            "docking", "docked", "undocking"};
  return m <= M_UNDOCKING ? n[m] : "?";
}

const char *dockName(DockResult d) {
  switch (d) {
    case DOCK_NONE: return "none";
    case DOCK_RUNNING: return "running";
    case DOCK_OK: return "docked";
    case DOCK_NO_BEACON: return "no_beacon";
    case DOCK_TIMEOUT: return "timeout";
    case DOCK_MISSED: return "missed";
    case DOCK_NO_CHARGE: return "no_charge";
  }
  return "?";
}

const char *cmdName(CmdType c) {
  static const char *n[] = {"NONE", "STOP", "FORWARD", "BACKWARD", "LEFT", "RIGHT", "DOCK", "UNDOCK",
                            "MOVE", "TURN", "RESET", "TEST", "CAL", "DIRTEST"};
  return c <= CMD_DIRTEST ? n[c] : "?";
}
