// Denge Robotu v2 - hardware layer: IMU, motors, encoders, IR receivers, analog sense.
#pragma once
#include <Arduino.h>

// ---- IMU ----
struct ImuSample {
  float fwd, up;            // accelerometer along robot forward / up, in g
  float pitchRate, yawRate; // deg/s, bias removed; pitch + = leaning forward, yaw + = turning left
};
bool imuInit();                       // false if no MPU9250/6500 answered
bool imuRead(ImuSample &s);           // false on an I2C error
bool imuCalibrateGyro(uint16_t samples = 400);   // robot must be still; false if it moved
uint8_t imuWhoAmI();
bool imuAccelAverage(float out[3], float &gyroMax, int n);   // raw accel (g, no offsets) averaged over n reads; false on I2C errors
void i2cScan(Print &out);             // lists every I2C address that answers, plus the SDA/SCL line levels
void imuPrintRaw(Print &out);         // raw accel (g) and gyro (deg/s) on the chip's own X/Y/Z, to work out the mounting

// ---- motors (TB6612FNG) ----
enum MotorMode : uint8_t { MOTOR_OFF, MOTOR_BRAKE, MOTOR_DRIVE };
void motorsInit();
void motorsSetMode(MotorMode m);      // OFF: standby (wheels free), BRAKE: short brake, DRIVE: follow motorsWrite
void motorsWrite(float left, float right);   // -1..1, positive drives the robot forward
MotorMode motorsMode();

// ---- encoders (PCNT, 4x quadrature) ----
void encodersInit();
void encodersRead(int32_t &left, int32_t &right);   // counts, positive = wheel moved forward
void encodersReset();

// ---- IR beacon receivers ----
void irInit();
void irTick();                        // call every 50 ms; updates the sliding window
void irHits(uint8_t &left, uint8_t &right);   // valid beacon frames in the last IR_WINDOW_MS

// ---- analog sense ----
float readVbat();                     // V, 0 if not fitted
float readDockVolts();                // V on the copper + plate, 0 if not fitted
