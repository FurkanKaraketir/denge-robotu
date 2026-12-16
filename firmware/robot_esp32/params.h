// Denge Robotu v2 - tunable parameters. Change at run time with "set <name> <value>", keep with "save".
#pragma once
#include <Arduino.h>

struct Params {
  // balance point and inner (angle) loop. Motor command is -1..1.
  // directions (+1 / -1), checked with "dirtest"
  float motorL, motorR;   // a positive command must turn the wheel forward
  float encL, encR;       // forward wheel motion must count up
  float accOffX, accOffY, accOffZ;   // g, accelerometer zero offsets on the chip's own axes; set by "acal"
  float imuOffset;   // deg, what the IMU reads at the balance point (its mounting tilt); set by "cal"
  float trim;        // deg, pitch at which the robot balances, after imuOffset (cal sets 0; fine-tune with "trim")
  float kpA;         // per deg of pitch error
  float kdA;         // per deg/s of pitch rate
  float kiA;         // per deg*s
  // outer loop: speed and position -> pitch target (deg)
  float kpV;         // deg per m/s of speed error
  float kiV;         // deg per m of integrated speed error
  float kpX;         // deg per m of position error
  float tiltMax;     // deg, limit of the pitch target the outer loop may ask for
  float kffV;        // motor command per m/s of measured speed (back-EMF compensation; keep below ~1, too high runs away)
  // steering
  float kpR;         // per deg/s of yaw-rate error
  float kiR;         // per deg of integrated yaw-rate error
  float kpPsi;       // 1/s, heading error -> yaw-rate target
  // motor output
  float pwmMax;      // 1.0 for 12 V N20; ~0.5 for 6 V N20 on 3S
  float deadband;    // added to any non-zero command to overcome gearbox friction
  // motion profiles (glove commands)
  float moveDist;    // m per forward/backward command (spec C2: ~0.5 m)
  float moveV;       // m/s
  float moveA;       // m/s^2
  float turnAngle;   // deg per left/right command (spec C2: ~90 deg)
  float turnRate;    // deg/s
  float turnAcc;     // deg/s^2
  float gloveHold;   // glove: 1 = moves only while the gesture is held (hand level = STOP), 0 = each gesture starts one full move
  // docking
  float dockV;       // m/s approach speed
  float dockSteer;   // deg/s yaw rate at full left/right IR imbalance
  float searchRate;  // deg/s while turning on the spot looking for the beacon
  float dockBackoff; // m to back off after touching the dock, before tipping onto the pins
  float dockTip;     // deg past the balance point to lean before the wheels are braked
  float autoDock;    // s idle with the beacon in view before docking starts by itself, 0 = off
};

extern Params P;

void paramsDefaults();
void paramsLoad();                    // defaults, then whatever was saved
bool paramsSave();
bool paramsSet(const char *name, float value);
void paramsPrint(Print &out);
