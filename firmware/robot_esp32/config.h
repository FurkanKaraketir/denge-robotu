// Denge Robotu v2 - robot firmware configuration (ESP32 DevKit, WROOM module).
// Hardware constants live here; tunable gains live in params.cpp (changeable over serial/UDP and
// saved to flash with "save").
#pragma once
#include <Arduino.h>

// ---------------- pins (see README.html > Firmware > Pin map) ----------------
// TB6612FNG: A = left motor (AO1/AO2), B = right motor (BO1/BO2)
#define PIN_PWMA        25
#define PIN_AIN1        26
#define PIN_AIN2        27
#define PIN_PWMB        14
#define PIN_BIN1        13
#define PIN_BIN2         4
#define PIN_STBY        23      // LOW = driver in standby (motors free)
// GY-9250 (MPU9250 / 6500 / 9255) on I2C
#define PIN_SDA         21
#define PIN_SCL         22
// N20 magnetic encoders. GPIO 34-39 are input-only with no pull-ups: the encoder board needs
// its own pull-ups, or add 10k from each line to 3V3.
#define PIN_ENC_L_A     34
#define PIN_ENC_L_B     35
#define PIN_ENC_R_A     36
#define PIN_ENC_R_B     39
// VS1838B IR receivers (output LOW while a 38 kHz carrier is seen), powered from 3V3
#define PIN_IR_L        16
#define PIN_IR_R        17
// LEDs: status = the DevKit's own blue LED on GPIO 2 (active HIGH). For external top-plate LEDs
// instead, use 18 (status) and 19 (dock contact), each through 330 ohm. -1 = no dock-contact LED.
#define PIN_LED_STATUS   2
#define PIN_LED_DOCK    -1
// analog sense, ADC1 only (ADC2 cannot be used while Wi-Fi runs)
#define PIN_VBAT        32      // PDB VBAT -> 100k -> GPIO32 -> 20k -> GND (100 nF to GND optional)
#define PIN_DOCK_SENSE  33      // copper + plate (before the SS34) -> 100k -> GPIO33 -> 20k -> GND (100 nF optional)

// Set to 0 if a divider is not fitted: the feature is then skipped (docking falls back to stall
// detection, and telemetry reports vbat = 0).
#define VBAT_SENSE_FITTED  0      // not wired yet: 1 once the GPIO32 divider is in
#define DOCK_SENSE_FITTED  0      // not wired yet: 1 once the GPIO33 divider is in
#define DIVIDER_RATIO      ((100.0f + 20.0f) / 20.0f)   // = 6: 12.6 V -> 2.1 V, 3.3 V at 19.8 V

// ---------------- drive train ----------------
#define ENC_PPR         7.0f      // magnetic encoder pulses per motor revolution, per channel
#define GEAR_RATIO      100.0f    // N20 gearbox (300 rpm @ 12 V version is ~100:1)
#define WHEEL_D_M       0.065f    // TT wheel 65 mm
#define TRACK_M         0.225f    // wheel centre to wheel centre
#define COUNTS_PER_M    (ENC_PPR * 4.0f * GEAR_RATIO / (PI * WHEEL_D_M))   // 4x quadrature

// Direction signs: defaults only. They are the motorL / motorR / encL / encR parameters at run time:
// run "dirtest" with the wheels off the floor, fix with "set", keep with "save".
#define MOTOR_L_SIGN    (+1)
#define MOTOR_R_SIGN    (-1)      // the right motor is mirrored
#define ENC_L_SIGN      (+1)
#define ENC_R_SIGN      (-1)

#define PWM_FREQ_HZ     20000
#define PWM_BITS        10

// ---------------- IMU mounting ----------------
// Which IMU axis (0 = X, 1 = Y, 2 = Z) points along the robot's forward / up directions, and
// which gyro axis measures pitch (positive = leaning forward) and yaw (positive = turning left).
// Final build: GY-9250 4 cm behind the axle, chip Y toward the robot's front, Z up, X along the axle
// ("imu": upright gravity on +Z, lying on its front gravity on -Y). Its ~13 deg mounting tilt is left to "cal".
// Check with the "imu" command: lean forward -> pitch and pitch rate positive; turn left -> yaw rate positive.
#define IMU_FWD_AXIS     1
#define IMU_FWD_SIGN    (+1)
#define IMU_UP_AXIS      2
#define IMU_UP_SIGN     (+1)
#define IMU_PITCH_AXIS   0
#define IMU_PITCH_SIGN  (-1)
#define IMU_YAW_AXIS     2
#define IMU_YAW_SIGN    (+1)

// ---------------- control loop ----------------
#define LOOP_HZ          200
#define COMP_TAU_S       0.75f    // complementary filter time constant
#define FALL_ANGLE_DEG   45.0f    // motors off beyond this
#define START_ANGLE_DEG  4.0f     // hold the robot within this of the balance point for START_HOLD_MS to start
#define START_HOLD_MS    500

// ---------------- IR beacon (must match the dock firmware) ----------------
#define BEACON_ID        0xA5
#define IR_WINDOW_MS     250      // frames are counted over this window (dock sends ~33 frames/s)
#define IR_SWAP          0        // 1 if the receivers turn out to be swapped

// ---------------- docking ----------------
#define DOCK_LEAN_MIN_DEG   5.0f  // a docked robot rests at ~10 deg (CAD LEAN)
#define DOCK_LEAN_MAX_DEG  16.0f
#define DOCK_SENSE_ON_V     8.0f  // contact voltage above this = charger connected
#define DOCK_SENSE_OFF_V    6.0f
#define DOCK_CHARGE_TIMEOUT_MS 6000   // no contact voltage this long after docking -> undock and retry
#define DOCK_MAX_RETRIES    2
#define UNDOCK_DIST_M       0.25f

// ---------------- battery (3S LiPo) ----------------
#define VBAT_LOW_V          10.2f // status LED warns below this

// ---------------- wireless ----------------
#define WIFI_SSID_PREFIX    "DengeRobotu"
// The password lives in secrets.h, which is not in git: copy secrets.example.h to secrets.h.
#if __has_include("secrets.h")
#include "secrets.h"
#endif
#ifndef WIFI_PASS
#define WIFI_PASS           "change-me-123"   // placeholder, at least 8 characters
#endif
#define WIFI_CHANNEL        1            // the glove must send ESP-NOW on this channel
#define WIFI_TX_POWER       WIFI_POWER_11dBm   // lower = smaller current spikes (brownout); WIFI_POWER_19_5dBm = full range
#define UDP_PORT            4210
#define TELEMETRY_HZ_DEFAULT 1           // spec 5.2: the app receives data at 1 Hz
#define CLIENT_TIMEOUT_MS   5000         // a phone that sent nothing for this long stops getting telemetry
// Accept glove messages only from this MAC; all zero = accept any sender of a valid word.
#define GLOVE_MAC           {0, 0, 0, 0, 0, 0}
#define GLOVE_CONFIRM       2            // a new gesture counts after this many messages in a row (50 ms apart)
#define GLOVE_TIMEOUT_MS    300          // gloveHold: no message this long stops a glove motion