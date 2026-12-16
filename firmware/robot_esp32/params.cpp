// Denge Robotu v2 - parameter table with flash storage.
// The defaults are starting points for a ~600 g robot on N20 300 rpm motors: tune on the real robot
// (README.html > Firmware > First run and tuning).
#include "params.h"
#include "config.h"
#include <Preferences.h>

Params P;

struct ParamDef { const char *name; float *ptr; float def; };

static const ParamDef DEFS[] = {
  {"motorL",      &P.motorL,      MOTOR_L_SIGN},
  {"motorR",      &P.motorR,      MOTOR_R_SIGN},
  {"encL",        &P.encL,        ENC_L_SIGN},
  {"encR",        &P.encR,        ENC_R_SIGN},
  {"accOffX",     &P.accOffX,     0.0f},
  {"accOffY",     &P.accOffY,     0.0f},
  {"accOffZ",     &P.accOffZ,     0.0f},
  {"imuOffset",   &P.imuOffset,   0.0f},
  {"trim",        &P.trim,        0.0f},
  {"kpA",         &P.kpA,         0.080f},
  {"kdA",         &P.kdA,         0.0025f},
  {"kiA",         &P.kiA,         0.0f},
  {"kpV",         &P.kpV,         6.0f},
  {"kiV",         &P.kiV,         1.5f},
  {"kpX",         &P.kpX,         4.0f},
  {"tiltMax",     &P.tiltMax,     6.0f},
  {"kffV",        &P.kffV,        0.6f},
  {"kpR",         &P.kpR,         0.004f},
  {"kiR",         &P.kiR,         0.008f},
  {"kpPsi",       &P.kpPsi,       3.0f},
  {"pwmMax",      &P.pwmMax,      0.95f},
  {"deadband",    &P.deadband,    0.03f},
  {"moveDist",    &P.moveDist,    0.50f},
  {"moveV",       &P.moveV,       0.25f},
  {"moveA",       &P.moveA,       0.30f},
  {"turnAngle",   &P.turnAngle,   90.0f},
  {"turnRate",    &P.turnRate,    60.0f},
  {"turnAcc",     &P.turnAcc,     120.0f},
  {"gloveHold",   &P.gloveHold,   1.0f},
  {"dockV",       &P.dockV,       0.08f},
  {"dockSteer",   &P.dockSteer,   30.0f},
  {"searchRate",  &P.searchRate,  40.0f},
  {"dockBackoff", &P.dockBackoff, 0.012f},
  {"dockTip",     &P.dockTip,     2.5f},
  {"autoDock",    &P.autoDock,    0.0f},
};
static const size_t NDEFS = sizeof(DEFS) / sizeof(DEFS[0]);

void paramsDefaults() {
  for (size_t i = 0; i < NDEFS; i++) *DEFS[i].ptr = DEFS[i].def;
}

void paramsLoad() {
  paramsDefaults();
  Preferences pr;
  if (!pr.begin("denge", true)) return;
  for (size_t i = 0; i < NDEFS; i++)
    if (pr.isKey(DEFS[i].name)) *DEFS[i].ptr = pr.getFloat(DEFS[i].name, DEFS[i].def);
  pr.end();
}

bool paramsSave() {
  Preferences pr;
  if (!pr.begin("denge", false)) return false;
  for (size_t i = 0; i < NDEFS; i++) pr.putFloat(DEFS[i].name, *DEFS[i].ptr);
  pr.end();
  return true;
}

bool paramsSet(const char *name, float value) {
  for (size_t i = 0; i < NDEFS; i++)
    if (strcasecmp(name, DEFS[i].name) == 0) { *DEFS[i].ptr = value; return true; }
  return false;
}

void paramsPrint(Print &out) {
  for (size_t i = 0; i < NDEFS; i++) {
    out.printf("%-12s %g", DEFS[i].name, *DEFS[i].ptr);
    out.print(*DEFS[i].ptr != DEFS[i].def ? "  *\n" : "\n");
  }
}
