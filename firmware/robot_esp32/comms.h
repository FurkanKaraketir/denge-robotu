// Denge Robotu v2 - links: USB serial console, Wi-Fi soft AP with UDP telemetry for the phone app,
// a small web page, and ESP-NOW for the glove. All of them share one text command set.
#pragma once
#include <Arduino.h>
#include "control.h"

void commsBegin();
void commsLoop();
// run one text command ("forward", "move 1.0", "set kpA 0.09", ...); replies go to out
void runCommand(const char *line, Print &out, CmdSource src);
size_t telemetryJson(char *buf, size_t n, const Telemetry &t);
