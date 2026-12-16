// Denge Robotu v2 - balance control, motion commands and the docking sequence.
// Runs as a 200 Hz FreeRTOS task on core 1; other code talks to it through controlPost() and
// controlSnapshot() only.
#pragma once
#include <Arduino.h>

enum CmdType : uint8_t {
  CMD_NONE, CMD_STOP, CMD_FORWARD, CMD_BACKWARD, CMD_LEFT, CMD_RIGHT,
  CMD_DOCK, CMD_UNDOCK,
  CMD_MOVE,         // a = metres (+ forward)
  CMD_TURN,         // a = degrees (+ left)
  CMD_RESET_ODO,
  CMD_TEST_MOTOR,   // a = command -1..1, b = 0 left / 1 right; idle, fallen or balance; runs 1 s
  CMD_CALIBRATE,    // gyro bias + trim; only while idle or fallen, see ST_CAL
  CMD_DIRTEST,      // each wheel forward in turn, encoder counts reported; idle, fallen or balance
};

enum CmdSource : uint8_t { SRC_SERIAL, SRC_UDP, SRC_WEB, SRC_GLOVE };

struct Command {
  CmdType type;
  float a, b;
  CmdSource src;
};

enum RobotState : uint8_t {
  ST_INIT, ST_IDLE, ST_BALANCE,
  ST_DOCK_SEARCH, ST_DOCK_APPROACH, ST_DOCK_BACKOFF, ST_DOCK_TIP, ST_DOCK_SETTLE,
  ST_DOCKED, ST_UNDOCK, ST_FALLEN, ST_FAULT, ST_TEST,
  ST_CAL,           // motors off: wait until held upright and still, re-measure the gyro bias, average the tilt -> trim
  ST_DIRTEST,       // left wheel forward, pause, right wheel forward (wheels off the floor)
};

enum CalResult : int8_t {
  CAL_NONE = 0, CAL_RUNNING = 1,
  CAL_OK = 2,           // gyro bias and trim updated
  CAL_TRIM_ONLY = 3,    // trim updated; the gyro was not still enough, so it kept its old bias
  CAL_MOVED = -1,       // the robot moved while the tilt was being averaged
  CAL_TIMEOUT = -2,     // never held upright and still within CAL_WAIT_MS
};

enum Motion : uint8_t {
  M_IDLE, M_FALLEN, M_STATIC, M_RECOVERING, M_FORWARD, M_BACKWARD, M_LEFT, M_RIGHT,
  M_DOCKING, M_DOCKED, M_UNDOCKING,
};

enum DockResult : int8_t {
  DOCK_NONE = 0, DOCK_RUNNING = 1, DOCK_OK = 2,
  DOCK_NO_BEACON = -1, DOCK_TIMEOUT = -2, DOCK_MISSED = -3, DOCK_NO_CHARGE = -4,
};

struct Telemetry {
  uint32_t ms;
  RobotState state;
  Motion motion;
  float pitch, accPitch, pitchRate;   // deg, deg, deg/s (+ = leaning forward)
  float thetaRef;                     // deg, pitch the controller is aiming for
  float yaw, yawRate;                 // deg (+ = left), deg/s
  float x, speed, dist;               // m along the path (+ forward), m/s, m travelled since reset
  float uL, uR;                       // motor commands -1..1
  float vbat, vdock;                  // V
  int battPct;                        // 0..100, -1 if not measured
  bool charging;                      // contact voltage present (charger connected through the dock relay)
  bool docked;
  uint8_t irL, irR;                   // beacon frames in the last IR window
  DockResult dock;
  CmdType lastCmd;
  CmdSource lastSrc;
  uint32_t cmdCount;
  uint32_t loopUsMax;                 // worst control step time since the last snapshot reset
  uint32_t imuErrors;
  float accPitchRaw;                  // deg, accelerometer pitch before imuOffset
  CalResult cal;                      // last "cal" result
  uint16_t calCount;                  // +1 each time a "cal" finishes (ok or not)
  int32_t dirL, dirR;                 // last "dirtest": encoder counts while each wheel was driven forward
  uint16_t dirCount;                  // +1 each time a "dirtest" finishes
};

bool controlStart(Print &log);       // brings up the hardware, calibrates the gyro, starts the task
bool controlPost(const Command &c);  // queue a command for the control task
void controlSnapshot(Telemetry &t);
void controlResetLoopStats();

const char *stateName(RobotState s);
const char *motionName(Motion m);
const char *dockName(DockResult d);
const char *cmdName(CmdType c);
const char *calName(CalResult r);
