// Denge Robotu v2 - hardware layer.
#include "hw.h"
#include "config.h"
#include "params.h"
#include <Wire.h>
#include "driver/pulse_cnt.h"
#include "driver/gpio.h"
#include "esp_log.h"

// =====================================================================================
// IMU: MPU9250 / MPU6500 / MPU9255 (GY-9250). Only the accelerometer and gyro are used.
// =====================================================================================
static uint8_t imuAddr = 0x68;
static uint8_t imuId = 0;
static float gyroBias[3] = {0, 0, 0};
static const float ACC_LSB_PER_G = 8192.0f;     // +-4 g
static const float GYRO_LSB_PER_DPS = 65.5f;    // +-500 dps

static bool imuWrite(uint8_t reg, uint8_t val) {
  Wire.beginTransmission(imuAddr);
  Wire.write(reg);
  Wire.write(val);
  return Wire.endTransmission() == 0;
}

static bool imuReadBytes(uint8_t reg, uint8_t *buf, uint8_t n) {
  Wire.beginTransmission(imuAddr);
  Wire.write(reg);
  if (Wire.endTransmission(false) != 0) return false;
  if (Wire.requestFrom(imuAddr, n) != n) return false;
  for (uint8_t i = 0; i < n; i++) buf[i] = Wire.read();
  return true;
}

static bool imuRaw(float a[3], float g[3]) {
  uint8_t b[14];
  if (!imuReadBytes(0x3B, b, 14)) return false;
  for (int i = 0; i < 3; i++) {
    a[i] = (int16_t)((b[2 * i] << 8) | b[2 * i + 1]) / ACC_LSB_PER_G;
    g[i] = (int16_t)((b[8 + 2 * i] << 8) | b[9 + 2 * i]) / GYRO_LSB_PER_DPS;
  }
  return true;
}

uint8_t imuWhoAmI() { return imuId; }

bool imuAccelAverage(float out[3], float &gyroMax, int n) {
  float a[3], g[3];
  double s[3] = {0, 0, 0};
  int ok = 0;
  gyroMax = 0;
  for (int i = 0; i < n; i++) {
    if (imuRaw(a, g)) {
      for (int k = 0; k < 3; k++) {
        s[k] += a[k];
        float gk = fabsf(g[k] - gyroBias[k]);
        if (gk > gyroMax) gyroMax = gk;
      }
      ok++;
    }
    delay(2);
  }
  if (ok < n / 2) return false;
  for (int k = 0; k < 3; k++) out[k] = (float)(s[k] / ok);
  return true;
}

void imuPrintRaw(Print &out) {
  float a[3] = {0, 0, 0}, g[3] = {0, 0, 0}, sa[3] = {0, 0, 0}, sg[3] = {0, 0, 0};
  int ok = 0;
  for (int i = 0; i < 20; i++) {             // ~40 ms average
    if (imuRaw(a, g)) { for (int k = 0; k < 3; k++) { sa[k] += a[k]; sg[k] += g[k] - gyroBias[k]; } ok++; }
    delay(2);
  }
  if (!ok) { out.println("imu: no answer (send i2c)"); return; }
  for (int k = 0; k < 3; k++) { sa[k] /= ok; sg[k] /= ok; }
  out.printf("imu: raw acc g  X %+.3f  Y %+.3f  Z %+.3f  (|a| %.3f)\n", sa[0], sa[1], sa[2],
             sqrtf(sa[0] * sa[0] + sa[1] * sa[1] + sa[2] * sa[2]));
  sa[0] -= P.accOffX; sa[1] -= P.accOffY; sa[2] -= P.accOffZ;   // below: after the "acal" offsets
  int big = 0;
  for (int k = 1; k < 3; k++) if (fabsf(sa[k]) > fabsf(sa[big])) big = k;
  out.printf("imu: acc g  X %+.2f  Y %+.2f  Z %+.2f   gyro deg/s  X %+.1f  Y %+.1f  Z %+.1f   gravity mostly on %c%c\n",
             sa[0], sa[1], sa[2], sg[0], sg[1], sg[2], sa[big] > 0 ? '+' : '-', "XYZ"[big]);
  out.printf("imu: config uses fwd = %c%c, up = %c%c, pitch gyro = %c%c (%d/%d samples ok)\n",
             IMU_FWD_SIGN > 0 ? '+' : '-', "XYZ"[IMU_FWD_AXIS], IMU_UP_SIGN > 0 ? '+' : '-', "XYZ"[IMU_UP_AXIS],
             IMU_PITCH_SIGN > 0 ? '+' : '-', "XYZ"[IMU_PITCH_AXIS], ok, 20);
}

void i2cScan(Print &out) {
  Wire.begin(PIN_SDA, PIN_SCL, 400000);
  Wire.setTimeOut(5);
  int sda = gpio_get_level((gpio_num_t)PIN_SDA), scl = gpio_get_level((gpio_num_t)PIN_SCL);
  out.printf("i2c: SDA (GPIO %d) = %s, SCL (GPIO %d) = %s  (both should be HIGH when idle)\n",
             PIN_SDA, sda ? "HIGH" : "LOW", PIN_SCL, scl ? "HIGH" : "LOW");
  int n = 0;
  for (uint8_t a = 1; a < 127; a++) {
    Wire.beginTransmission(a);
    if (Wire.endTransmission() != 0) continue;
    n++;
    const char *what = (a == 0x68 || a == 0x69) ? "MPU6500/9250 (the IMU)"
                     : a == 0x0C ? "AK8963 magnetometer"
                     : (a == 0x76 || a == 0x77) ? "BMP280/BME280 (a pressure sensor, not an MPU)"
                     : "unknown";
    out.printf("i2c: device at 0x%02X  %s", a, what);
    if (a == 0x68 || a == 0x69) {
      uint8_t keep = imuAddr, id = 0;
      imuAddr = a;
      bool ok = imuReadBytes(0x75, &id, 1);
      imuAddr = keep;
      if (ok) out.printf(", WHO_AM_I = 0x%02X%s", id,
                         id == 0x71 ? " (MPU9250)" : id == 0x73 ? " (MPU9255)" : id == 0x70 ? " (MPU6500)"
                         : id == 0x68 ? " (MPU6050: not supported, different registers)" : "");
    }
    out.println();
  }
  if (!n) out.println(sda && scl
      ? "i2c: nothing answered. Lines are idle-high, so check: VCC and GND to the IMU board, SDA/SCL swapped, a broken jumper"
      : "i2c: nothing answered and a line is held LOW: SDA or SCL is shorted to GND, or the IMU board is unpowered");
}

bool imuInit() {
  Wire.begin(PIN_SDA, PIN_SCL, 400000);
  Wire.setTimeOut(5);
  const uint8_t addrs[2] = {0x68, 0x69};
  bool found = false;
  for (uint8_t a : addrs) {
    imuAddr = a;
    uint8_t id;
    if (imuReadBytes(0x75, &id, 1) && id != 0x00 && id != 0xFF) { imuId = id; found = true; break; }
  }
  if (!found) return false;
  imuWrite(0x6B, 0x80);          // PWR_MGMT_1: reset
  delay(100);
  imuWrite(0x6B, 0x01);          // clock = PLL gyro X
  imuWrite(0x6C, 0x00);          // all axes on
  imuWrite(0x1A, 0x03);          // CONFIG: gyro DLPF 41 Hz
  imuWrite(0x19, 0x00);          // SMPLRT_DIV: 1 kHz
  imuWrite(0x1B, 0x08);          // GYRO_CONFIG: +-500 dps
  imuWrite(0x1C, 0x08);          // ACCEL_CONFIG: +-4 g
  imuWrite(0x1D, 0x03);          // ACCEL_CONFIG2: accel DLPF 41 Hz (MPU6500/9250)
  delay(20);
  return true;
}

bool imuCalibrateGyro(uint16_t samples) {
  double sum[3] = {0, 0, 0}, sq[3] = {0, 0, 0};
  float a[3], g[3];
  uint16_t ok = 0;
  for (uint16_t i = 0; i < samples; i++) {
    if (imuRaw(a, g)) {
      for (int k = 0; k < 3; k++) { sum[k] += g[k]; sq[k] += (double)g[k] * g[k]; }
      ok++;
    }
    delay(3);
  }
  if (ok < samples / 2) return false;
  for (int k = 0; k < 3; k++) {
    double mean = sum[k] / ok;
    double var = sq[k] / ok - mean * mean;
    if (var > 1.5 * 1.5) return false;           // moved during calibration
    gyroBias[k] = (float)mean;
  }
  return true;
}

bool imuRead(ImuSample &s) {
  float a[3], g[3];
  if (!imuRaw(a, g)) return false;
  a[0] -= P.accOffX; a[1] -= P.accOffY; a[2] -= P.accOffZ;
  s.fwd = IMU_FWD_SIGN * a[IMU_FWD_AXIS];
  s.up = IMU_UP_SIGN * a[IMU_UP_AXIS];
  s.pitchRate = IMU_PITCH_SIGN * (g[IMU_PITCH_AXIS] - gyroBias[IMU_PITCH_AXIS]);
  s.yawRate = IMU_YAW_SIGN * (g[IMU_YAW_AXIS] - gyroBias[IMU_YAW_AXIS]);
  return true;
}

// =====================================================================================
// Motors: TB6612FNG
// =====================================================================================
static MotorMode motorMode = MOTOR_OFF;
static const uint32_t PWM_MAX_DUTY = (1u << PWM_BITS) - 1;

void motorsInit() {
  pinMode(PIN_STBY, OUTPUT);
  digitalWrite(PIN_STBY, LOW);
  const uint8_t dirPins[4] = {PIN_AIN1, PIN_AIN2, PIN_BIN1, PIN_BIN2};
  for (uint8_t p : dirPins) { pinMode(p, OUTPUT); digitalWrite(p, LOW); }
  ledcAttach(PIN_PWMA, PWM_FREQ_HZ, PWM_BITS);
  ledcAttach(PIN_PWMB, PWM_FREQ_HZ, PWM_BITS);
  ledcWrite(PIN_PWMA, 0);
  ledcWrite(PIN_PWMB, 0);
}

static void driveOne(uint8_t in1, uint8_t in2, uint8_t pwm, float u) {
  if (u > 0) { digitalWrite(in1, HIGH); digitalWrite(in2, LOW); }
  else if (u < 0) { digitalWrite(in1, LOW); digitalWrite(in2, HIGH); u = -u; }
  else { digitalWrite(in1, LOW); digitalWrite(in2, LOW); }
  if (u > 1) u = 1;
  ledcWrite(pwm, (uint32_t)(u * PWM_MAX_DUTY + 0.5f));
}

void motorsSetMode(MotorMode m) {
  motorMode = m;
  switch (m) {
    case MOTOR_OFF:
      ledcWrite(PIN_PWMA, 0); ledcWrite(PIN_PWMB, 0);
      digitalWrite(PIN_AIN1, LOW); digitalWrite(PIN_AIN2, LOW);
      digitalWrite(PIN_BIN1, LOW); digitalWrite(PIN_BIN2, LOW);
      digitalWrite(PIN_STBY, LOW);
      break;
    case MOTOR_BRAKE:      // IN1 = IN2 = H: short brake, whatever the PWM
      digitalWrite(PIN_AIN1, HIGH); digitalWrite(PIN_AIN2, HIGH);
      digitalWrite(PIN_BIN1, HIGH); digitalWrite(PIN_BIN2, HIGH);
      ledcWrite(PIN_PWMA, PWM_MAX_DUTY); ledcWrite(PIN_PWMB, PWM_MAX_DUTY);
      digitalWrite(PIN_STBY, HIGH);
      break;
    case MOTOR_DRIVE:
      ledcWrite(PIN_PWMA, 0); ledcWrite(PIN_PWMB, 0);
      digitalWrite(PIN_STBY, HIGH);
      break;
  }
}

MotorMode motorsMode() { return motorMode; }

void motorsWrite(float left, float right) {
  if (motorMode != MOTOR_DRIVE) return;
  driveOne(PIN_AIN1, PIN_AIN2, PIN_PWMA, (P.motorL < 0 ? -1 : 1) * left);
  driveOne(PIN_BIN1, PIN_BIN2, PIN_PWMB, (P.motorR < 0 ? -1 : 1) * right);
}

// =====================================================================================
// Encoders: ESP32 pulse counter, 4x quadrature, accumulated past the 16-bit hardware limit
// =====================================================================================
static pcnt_unit_handle_t encUnit[2] = {nullptr, nullptr};
static const int ENC_LIMIT = 30000;

static void encSetup(int idx, int pinA, int pinB) {
  pcnt_unit_config_t ucfg = {};
  ucfg.high_limit = ENC_LIMIT;
  ucfg.low_limit = -ENC_LIMIT;
  ucfg.flags.accum_count = 1;
  ESP_ERROR_CHECK(pcnt_new_unit(&ucfg, &encUnit[idx]));
  pcnt_glitch_filter_config_t fcfg = {};
  fcfg.max_glitch_ns = 1000;
  ESP_ERROR_CHECK(pcnt_unit_set_glitch_filter(encUnit[idx], &fcfg));

  pcnt_chan_config_t ca = {};
  ca.edge_gpio_num = pinA;
  ca.level_gpio_num = pinB;
  pcnt_channel_handle_t chA;
  ESP_ERROR_CHECK(pcnt_new_channel(encUnit[idx], &ca, &chA));
  pcnt_chan_config_t cb = {};
  cb.edge_gpio_num = pinB;
  cb.level_gpio_num = pinA;
  pcnt_channel_handle_t chB;
  ESP_ERROR_CHECK(pcnt_new_channel(encUnit[idx], &cb, &chB));

  pcnt_channel_set_edge_action(chA, PCNT_CHANNEL_EDGE_ACTION_DECREASE, PCNT_CHANNEL_EDGE_ACTION_INCREASE);
  pcnt_channel_set_level_action(chA, PCNT_CHANNEL_LEVEL_ACTION_KEEP, PCNT_CHANNEL_LEVEL_ACTION_INVERSE);
  pcnt_channel_set_edge_action(chB, PCNT_CHANNEL_EDGE_ACTION_INCREASE, PCNT_CHANNEL_EDGE_ACTION_DECREASE);
  pcnt_channel_set_level_action(chB, PCNT_CHANNEL_LEVEL_ACTION_KEEP, PCNT_CHANNEL_LEVEL_ACTION_INVERSE);

  pcnt_unit_add_watch_point(encUnit[idx], ENC_LIMIT);
  pcnt_unit_add_watch_point(encUnit[idx], -ENC_LIMIT);
  ESP_ERROR_CHECK(pcnt_unit_enable(encUnit[idx]));
  ESP_ERROR_CHECK(pcnt_unit_clear_count(encUnit[idx]));
  ESP_ERROR_CHECK(pcnt_unit_start(encUnit[idx]));
}

void encodersInit() {
  pinMode(PIN_ENC_L_A, INPUT); pinMode(PIN_ENC_L_B, INPUT);
  pinMode(PIN_ENC_R_A, INPUT); pinMode(PIN_ENC_R_B, INPUT);
  // The PCNT driver tries to enable the internal pull-ups, which GPIO 34-39 do not have, and logs
  // 8 harmless "input-only pad has no internal PU" errors. Silence the gpio tag meanwhile.
  esp_log_level_t gpioLog = esp_log_level_get("gpio");
  esp_log_level_set("gpio", ESP_LOG_NONE);
  encSetup(0, PIN_ENC_L_A, PIN_ENC_L_B);
  encSetup(1, PIN_ENC_R_A, PIN_ENC_R_B);
  esp_log_level_set("gpio", gpioLog);
}

void encodersRead(int32_t &left, int32_t &right) {
  int l = 0, r = 0;
  pcnt_unit_get_count(encUnit[0], &l);
  pcnt_unit_get_count(encUnit[1], &r);
  left = (P.encL < 0 ? -1 : 1) * l;
  right = (P.encR < 0 ? -1 : 1) * r;
}

void encodersReset() {
  pcnt_unit_clear_count(encUnit[0]);
  pcnt_unit_clear_count(encUnit[1]);
}

// =====================================================================================
// IR beacon receivers. The dock sends frames of: header mark 2400 us, then 8 bits MSB first,
// each = space 600 us + mark 600 us (0) or 1200 us (1). Frame value BEACON_ID, ~30 ms period.
// The VS1838B output is LOW while it sees the carrier (a "mark").
// =====================================================================================
struct IrChan {
  uint8_t pin;
  volatile uint32_t lastEdge;
  volatile uint32_t frames;
  volatile int8_t bits;          // -1 = waiting for a header
  volatile uint8_t value;
};
static IrChan irCh[2] = {{PIN_IR_L, 0, 0, -1, 0}, {PIN_IR_R, 0, 0, -1, 0}};
static const uint8_t IR_SLOTS = IR_WINDOW_MS / 50;
static uint8_t irRing[2][IR_SLOTS];
static uint32_t irPrev[2] = {0, 0};
static uint8_t irIdx = 0;

static void IRAM_ATTR irIsr(void *arg) {
  IrChan *c = (IrChan *)arg;
  uint32_t now = micros();
  uint32_t d = now - c->lastEdge;
  c->lastEdge = now;
  bool level = digitalRead(c->pin);
  if (level) {                              // rising: a mark just ended
    if (d >= 1800 && d <= 3300) { c->bits = 0; c->value = 0; return; }
    if (c->bits < 0) return;
    uint8_t bit;
    if (d >= 300 && d < 900) bit = 0;
    else if (d >= 900 && d <= 1700) bit = 1;
    else { c->bits = -1; return; }
    c->value = (c->value << 1) | bit;
    c->bits = c->bits + 1;
    if (c->bits == 8) {
      if (c->value == BEACON_ID) c->frames = c->frames + 1;
      c->bits = -1;
    }
  } else {                                  // falling: a space just ended
    if (c->bits >= 0 && (d < 250 || d > 1200)) c->bits = -1;
  }
}

void irInit() {
  for (int i = 0; i < 2; i++) {
    pinMode(irCh[i].pin, INPUT_PULLUP);
    attachInterruptArg(digitalPinToInterrupt(irCh[i].pin), irIsr, &irCh[i], CHANGE);
  }
  memset(irRing, 0, sizeof(irRing));
}

void irTick() {
  for (int i = 0; i < 2; i++) {
    uint32_t f = irCh[i].frames;
    uint32_t n = f - irPrev[i];
    irPrev[i] = f;
    irRing[i][irIdx] = n > 255 ? 255 : n;
  }
  irIdx = (irIdx + 1) % IR_SLOTS;
}

void irHits(uint8_t &left, uint8_t &right) {
  uint16_t s[2] = {0, 0};
  for (int i = 0; i < 2; i++)
    for (int k = 0; k < IR_SLOTS; k++) s[i] += irRing[i][k];
#if IR_SWAP
  left = s[1] > 255 ? 255 : s[1]; right = s[0] > 255 ? 255 : s[0];
#else
  left = s[0] > 255 ? 255 : s[0]; right = s[1] > 255 ? 255 : s[1];
#endif
}

// =====================================================================================
// Analog sense
// =====================================================================================
static float readDivider(uint8_t pin) {
  uint32_t mv = 0;
  for (int i = 0; i < 4; i++) mv += analogReadMilliVolts(pin);
  return mv / 4.0f / 1000.0f * DIVIDER_RATIO;
}

float readVbat() {
#if VBAT_SENSE_FITTED
  return readDivider(PIN_VBAT);
#else
  return 0;
#endif
}

float readDockVolts() {
#if DOCK_SENSE_FITTED
  return readDivider(PIN_DOCK_SENSE);
#else
  return 0;
#endif
}
