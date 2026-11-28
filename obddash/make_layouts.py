"""Generate the bundled layouts (python -m obddash.make_layouts).

Every bundled layout has one purpose. "drive" is the everyday dashboard and the default; the others each help
diagnose one kind of problem and show every value needed to understand it, on one screen, with time-aligned
charts. Each comes in two sizes: the PC dashboard (1280x720) and the head unit's usable area (1024x420).

Bundled layouts carry "builtin": true. Layouts saved from the editor drop that flag and are the user's own, so
they are never replaced or removed. This script rewrites the bundled files and deletes bundled files that are no
longer generated.
"""
import json
from pathlib import Path

OUT = Path(__file__).with_name("layouts")
PC = {"w": 1280, "h": 720}
HU = {"w": 1024, "h": 420}
AMBER, GREEN = "#f5b74a", "#3ecf8e"


def W(type_, x, y, w, h, **kw):
    return {"type": type_, "x": x, "y": y, "w": w, "h": h, **kw}


def num(x, y, w, h, ch, label, rate=4, **kw):
    return W("number", x, y, w, h, channel=ch, label=label, rate=rate, **kw)


def chart(x, y, w, h, chans, label, window=30, rate=8, **kw):
    return W("chart", x, y, w, h, channels=chans, label=label, window=window, rate=rate, **kw)


def lamp(x, y, w, h, ch, label, color="", blink=False, op="truthy", threshold=""):
    return W("lamp", x, y, w, h, channel=ch, label=label, onColor=color, blink=blink, op=op, threshold=threshold, rate=2)


TRIM = dict(warnLow=-10, alarmLow=-18, warnHigh=10, alarmHigh=18)
COOLANT = dict(warnHigh=100, alarmHigh=108)
VOLTS = dict(warnLow=13.2, alarmLow=12.5, warnHigh=14.8, alarmHigh=15.2, decimals=2)
O2_CHART = dict(ymin=0, ymax=1, ref=0.45)


def layout(name, target, purpose, help_, widgets):
    return {"schema": 1, "builtin": True, "target": target, "name": name, "purpose": purpose, "help": help_,
            "canvas": PC if target == "pc" else HU, "grid": 10 if target == "pc" else 4,
            "pages": [{"name": name, "widgets": widgets}]}


# ------------------------------------------------------------------------------------------- drive (default)
DRIVE = ("Drive", "Everyday driving: speed, RPM, gear, temperature, charging and the warnings that matter.",
         "The default dashboard. Lamps light when something needs attention: the check-engine light, an overheating "
         "engine, low charging voltage, or the engine computer falling back to its fault fuel map.")
drive_pc = [
    W("dial", 20, 20, 440, 440, channel="rpm", label="RPM", min=0, max=7000, warnHigh=5500, alarmHigh=6200, rate=10),
    num(480, 20, 380, 280, "speed", "Speed", rate=4),
    num(480, 310, 185, 150, "gear", "Gear"), num(675, 310, 185, 150, "kmpl", "Economy (est.)", rate=2),
    W("bar", 880, 20, 380, 100, channel="coolant", label="Coolant", min=40, max=120, rate=1, **COOLANT),
    W("bar", 880, 130, 380, 100, channel="voltage", label="Charging", min=11, max=15.5, rate=1, **VOLTS),
    num(880, 240, 185, 220, "fuel_lph", "Fuel (est.)", rate=2), num(1075, 240, 185, 220, "load", "Engine load"),
    lamp(20, 480, 300, 70, "mil", "Check engine"),
    lamp(330, 480, 300, 70, "coolant", "Overheating", op=">=", threshold="105", blink=True),
    lamp(640, 480, 300, 70, "voltage", "Low charging", color=AMBER, op="<", threshold="12.8"),
    lamp(950, 480, 310, 70, "fault_mode", "Fuel: fault mode", color=AMBER),
    chart(20, 570, 1240, 130, "speed", "Speed, last 5 min", window=300, rate=2, ymin=0, ymax=140),
]
drive_hu = [
    W("dial", 8, 8, 300, 300, channel="rpm", label="RPM", min=0, max=7000, warnHigh=5500, alarmHigh=6200, rate=10),
    num(316, 8, 330, 196, "speed", "km/h", unit=" "),
    num(316, 212, 161, 96, "gear", "Gear"), num(485, 212, 161, 96, "kmpl", "km/L (est.)", rate=2),
    W("bar", 654, 8, 362, 96, channel="coolant", label="Coolant", min=40, max=120, rate=1, **COOLANT),
    W("bar", 654, 112, 362, 96, channel="voltage", label="Charging", min=11, max=15.5, rate=1, **VOLTS),
    num(654, 212, 177, 96, "fuel_lph", "L/h (est.)", rate=2), num(839, 212, 177, 96, "load", "Load"),
    lamp(8, 316, 246, 52, "mil", "Check engine"),
    lamp(262, 316, 246, 52, "coolant", "Overheating", op=">=", threshold="105", blink=True),
    lamp(516, 316, 246, 52, "voltage", "Low charging", color=AMBER, op="<", threshold="12.8"),
    lamp(770, 316, 246, 52, "fault_mode", "Fault mode", color=AMBER),
]

# ------------------------------------------------------------------------------------------- hesitation & stalling
HES = ("Hesitation & stalling",
       "The engine stumbles or won't rev when you press the pedal, or stalls: see the pedal, what the engine did, "
       "and whether the O2 sensor signal dropped out.",
       "Read the charts top to bottom at the same moment. Pedal up but RPM flat or falling = hesitation. "
       "A healthy O2 sensor (warm engine) keeps swinging between about 0.1 and 0.9 V; flat near 0.45 V means the "
       "engine computer has lost the signal, and \"Fuel: fault mode\" follows. The fuel trim shows the mixture "
       "correction: a deep negative drift while the O2 is stuck makes the engine run lean and stumble.")
hes_pc = [
    chart(20, 20, 900, 160, "pedal_d,throttle_cmd", "Pedal vs throttle opening (%)", ymin=0, ymax=100),
    chart(20, 190, 900, 160, "rpm", "Engine RPM", ymin=0, ymax=4000),
    chart(20, 360, 900, 160, "o2_b1s1", "Upstream O2 sensor (V)", **O2_CHART),
    chart(20, 530, 900, 170, "stft", "Short-term fuel trim (%)", rate=4, ymin=-25, ymax=25, ref=0),
    num(940, 20, 155, 120, "pedal_d", "Pedal", rate=8), num(1105, 20, 155, 120, "rpm", "RPM", rate=8),
    num(940, 150, 155, 120, "o2_b1s1", "O2 sensor", rate=8, decimals=2), num(1105, 150, 155, 120, "speed", "Speed"),
    num(940, 280, 320, 80, "fuel_status", "Fuel system", rate=2),
    lamp(940, 370, 320, 70, "o2_dead", "O2 signal dead", blink=True),
    lamp(940, 450, 320, 70, "fault_mode", "Fuel: fault mode", color=AMBER),
    lamp(940, 530, 320, 70, "mil", "Check engine"),
    num(940, 610, 155, 90, "map", "Manifold"), num(1105, 610, 155, 90, "gear", "Gear"),
]
hes_hu = [
    chart(8, 8, 784, 132, "pedal_d,throttle_cmd", "Pedal vs throttle (%)", ymin=0, ymax=100),
    chart(8, 144, 784, 132, "rpm", "RPM", ymin=0, ymax=4000),
    chart(8, 280, 784, 132, "o2_b1s1", "O2 sensor (V)", **O2_CHART),
    num(800, 8, 216, 72, "pedal_d", "Pedal", rate=8), num(800, 84, 216, 72, "rpm", "RPM", rate=8),
    num(800, 160, 216, 72, "o2_b1s1", "O2", rate=8, decimals=2), num(800, 236, 216, 72, "stft", "Fuel trim", **TRIM),
    lamp(800, 312, 216, 48, "fault_mode", "Fault mode", color=AMBER),
    lamp(800, 364, 216, 48, "o2_dead", "O2 dead", blink=True),
]

# ------------------------------------------------------------------------------------------- O2 sensor test
O2T = ("O2 sensor test",
       "Check the upstream O2 sensor the workshop way: warm engine, hold about 2000 rpm, then press and release "
       "the pedal a few times.",
       "Wait until the coolant is above 80 °C and \"Closed loop\" is lit. Hold about 2000 rpm: the upstream sensor "
       "should swing below 0.3 V and above 0.6 V several times every 10 seconds. Flat near 0.45 V is a lost signal "
       "(wiring or sensor). Slow, shallow swings point to an aged sensor. The downstream sensor should stay much "
       "steadier than the upstream one; if it copies it, the catalytic converter is worn.")
o2_pc = [
    chart(20, 20, 1240, 300, "o2_b1s1,o2_b1s2", "O2 sensors: upstream (1) and downstream (2), V", rate=10, **O2_CHART),
    chart(20, 340, 800, 170, "stft,ltft", "Fuel trims (%)", window=60, rate=4, ymin=-25, ymax=25, ref=0),
    num(840, 340, 200, 170, "o2_activity", "Switches / 10 s", warnLow=4, alarmLow=1),
    num(1060, 340, 200, 170, "coolant", "Coolant", rate=1, warnLow=75),
    num(20, 530, 300, 170, "rpm", "RPM (hold about 2000)", rate=8),
    num(340, 530, 480, 80, "fuel_status", "Fuel system", rate=2),
    lamp(340, 620, 235, 80, "closed_loop", "Closed loop", color=GREEN),
    lamp(585, 620, 235, 80, "fault_mode", "Fault mode", color=AMBER),
    lamp(840, 530, 420, 80, "o2_dead", "O2 signal dead", blink=True),
    num(840, 620, 200, 80, "o2_b1s1", "Upstream", rate=10, decimals=3),
    num(1060, 620, 200, 80, "o2_b1s2", "Downstream", rate=10, decimals=3),
]
o2_hu = [
    chart(8, 8, 1008, 200, "o2_b1s1,o2_b1s2", "O2 upstream (1) / downstream (2), V", rate=10, **O2_CHART),
    num(8, 216, 200, 94, "rpm", "RPM (hold ~2000)", rate=8), num(8, 318, 200, 94, "coolant", "Coolant", rate=1, warnLow=75),
    num(216, 216, 200, 94, "o2_activity", "Switches/10 s", warnLow=4, alarmLow=1),
    num(216, 318, 200, 94, "stft", "Fuel trim", **TRIM),
    lamp(424, 216, 290, 60, "closed_loop", "Closed loop", color=GREEN),
    lamp(424, 284, 290, 60, "fault_mode", "Fault mode", color=AMBER),
    lamp(424, 352, 290, 60, "o2_dead", "O2 dead", blink=True),
    chart(722, 216, 294, 196, "stft,ltft", "Trims (%)", window=60, rate=4, ymin=-25, ymax=25, ref=0),
]

# ------------------------------------------------------------------------------------------- rough idle
IDLE = ("Rough idle",
        "Idle that hunts, dips or dies when you stop: RPM stability, with the air, spark and fuel the engine "
        "computer is using.",
        "Watch with the car stopped and the engine warm. A healthy idle holds within about ±50 rpm. Dips with "
        "manifold pressure rising point to an air or misfire problem; dips that follow electrical load (lights, fan, "
        "AC) show up in the voltage; big ignition timing swings are the computer fighting to hold the idle. Idle "
        "that is worse in fault mode than in closed loop points back at the O2 signal.")
idle_pc = [
    chart(20, 20, 900, 220, "rpm", "Engine RPM", window=60, ymin=0, ymax=1500),
    chart(20, 250, 900, 150, "map", "Manifold pressure (kPa)", window=60, ymin=0, ymax=100),
    chart(20, 410, 900, 140, "timing", "Ignition timing (°)", window=60, ymin=-10, ymax=30),
    chart(20, 560, 900, 140, "stft", "Short-term fuel trim (%)", window=60, rate=4, ymin=-25, ymax=25, ref=0),
    num(940, 20, 155, 110, "rpm", "RPM", rate=8), num(1105, 20, 155, 110, "map", "Manifold", rate=6),
    num(940, 140, 155, 110, "timing", "Timing", rate=6), num(1105, 140, 155, 110, "throttle", "Throttle", rate=6),
    num(940, 260, 155, 110, "load", "Load"), num(1105, 260, 155, 110, "voltage", "Voltage", rate=2, **VOLTS),
    num(940, 380, 155, 110, "coolant", "Coolant", rate=1, **COOLANT), num(1105, 380, 155, 110, "iat", "Intake air", rate=1),
    lamp(940, 500, 320, 60, "fault_mode", "Fuel: fault mode", color=AMBER),
    lamp(940, 570, 320, 60, "closed_loop", "Closed loop", color=GREEN),
    lamp(940, 640, 320, 60, "mil", "Check engine"),
]
idle_hu = [
    chart(8, 8, 640, 200, "rpm", "RPM", window=60, ymin=0, ymax=1500),
    chart(8, 216, 316, 196, "map", "Manifold (kPa)", window=60, ymin=0, ymax=100),
    chart(332, 216, 316, 196, "timing", "Timing (°)", window=60, ymin=-10, ymax=30),
    num(656, 8, 176, 96, "rpm", "RPM", rate=8), num(840, 8, 176, 96, "map", "Manifold", rate=6),
    num(656, 112, 176, 96, "throttle", "Throttle", rate=6), num(840, 112, 176, 96, "stft", "Fuel trim", **TRIM),
    num(656, 216, 176, 96, "voltage", "Voltage", rate=2, **VOLTS), num(840, 216, 176, 96, "coolant", "Coolant", rate=1, **COOLANT),
    lamp(656, 312, 360, 48, "fault_mode", "Fault mode", color=AMBER),
    lamp(656, 364, 360, 48, "closed_loop", "Closed loop", color=GREEN),
]

# ------------------------------------------------------------------------------------------- lean / rich
MIX = ("Lean / rich mixture",
       "Codes P0171 / P0172, fuel smell, poor economy: how much the engine computer corrects the mixture, and when.",
       "Fuel trims near 0 % are healthy; beyond ±10 % the computer is compensating for something. Positive trims "
       "that are high at idle and shrink as load rises point to a vacuum leak; positive trims that grow with load "
       "point to weak fuel delivery or a dirty injector. Negative trims mean too much fuel (leaking injector, purge "
       "valve stuck open, or a wrong O2 reading). Trims only mean something in closed loop.")
mix_pc = [
    chart(20, 20, 900, 300, "stft,ltft,trim_total", "Fuel trims: short, long and total (%)", window=120, rate=4,
          ymin=-30, ymax=30, ref=0),
    chart(20, 340, 900, 170, "o2_b1s1", "Upstream O2 sensor (V)", window=60, **O2_CHART),
    chart(20, 530, 900, 170, "load", "Engine load (%)", window=120, rate=4, ymin=0, ymax=100),
    num(940, 20, 155, 110, "stft", "Short trim", **TRIM), num(1105, 20, 155, 110, "ltft", "Long trim", **TRIM),
    num(940, 140, 155, 110, "trim_total", "Total trim", warnLow=-15, alarmLow=-22, warnHigh=15, alarmHigh=22),
    num(1105, 140, 155, 110, "map", "Manifold", rate=6),
    num(940, 260, 155, 110, "iat", "Intake air", rate=1), num(1105, 260, 155, 110, "purge", "EVAP purge", rate=1),
    num(940, 380, 155, 110, "rpm", "RPM", rate=6), num(1105, 380, 155, 110, "fuel_lph", "Fuel (est.)", rate=2),
    lamp(940, 500, 320, 60, "closed_loop", "Closed loop", color=GREEN),
    lamp(940, 570, 320, 60, "fault_mode", "Fuel: fault mode", color=AMBER),
    lamp(940, 640, 320, 60, "mil", "Check engine"),
]
mix_hu = [
    chart(8, 8, 640, 200, "stft,ltft,trim_total", "Trims: short / long / total (%)", window=120, rate=4,
          ymin=-30, ymax=30, ref=0),
    chart(8, 216, 640, 196, "o2_b1s1", "O2 sensor (V)", window=60, **O2_CHART),
    num(656, 8, 176, 96, "stft", "Short trim", **TRIM), num(840, 8, 176, 96, "ltft", "Long trim", **TRIM),
    num(656, 112, 176, 96, "trim_total", "Total", warnLow=-15, alarmLow=-22, warnHigh=15, alarmHigh=22),
    num(840, 112, 176, 96, "load", "Load"),
    num(656, 216, 176, 96, "map", "Manifold", rate=6), num(840, 216, 176, 96, "iat", "Intake air", rate=1),
    lamp(656, 312, 360, 48, "closed_loop", "Closed loop", color=GREEN),
    lamp(656, 364, 360, 48, "fault_mode", "Fault mode", color=AMBER),
]

# ------------------------------------------------------------------------------------------- throttle & pedal
THR = ("Throttle & pedal sensors",
       "No response to the pedal, limp mode, codes P2135 / P2138 / P0120–P0123: the electronic throttle and its "
       "sensors.",
       "Each pedal and throttle has two sensors that must move together: D with E, A with B. A gap that opens or "
       "a jump on one line is a sensor or wiring fault. The commanded throttle should follow the pedal within a "
       "fraction of a second, and the measured throttle should follow the command. A throttle that is commanded "
       "but doesn't move points at the throttle body.")
thr_pc = [
    chart(20, 20, 900, 220, "pedal_d,pedal_e", "Pedal sensors D and E (%)", ymin=0, ymax=100),
    chart(20, 250, 900, 220, "throttle_cmd,throttle,throttle_b", "Throttle: commanded, sensor A, sensor B (%)",
          ymin=0, ymax=100),
    chart(20, 480, 900, 220, "rpm", "Engine RPM", ymin=0, ymax=6000),
    num(940, 20, 155, 120, "pedal_d", "Pedal D", rate=8), num(1105, 20, 155, 120, "pedal_e", "Pedal E", rate=8),
    num(940, 150, 155, 120, "throttle_cmd", "Commanded", rate=8), num(1105, 150, 155, 120, "throttle", "Throttle A", rate=8),
    num(940, 280, 155, 120, "throttle_b", "Throttle B", rate=8), num(1105, 280, 155, 120, "throttle_rel", "Relative", rate=8),
    lamp(940, 410, 320, 70, "mil", "Check engine"),
    W("dtc", 940, 490, 320, 210),
]
thr_hu = [
    chart(8, 8, 640, 132, "pedal_d,pedal_e", "Pedal D / E (%)", ymin=0, ymax=100),
    chart(8, 144, 640, 132, "throttle_cmd,throttle,throttle_b", "Throttle: cmd / A / B (%)", ymin=0, ymax=100),
    chart(8, 280, 640, 132, "rpm", "RPM", ymin=0, ymax=6000),
    num(656, 8, 176, 96, "pedal_d", "Pedal D", rate=8), num(840, 8, 176, 96, "pedal_e", "Pedal E", rate=8),
    num(656, 112, 176, 96, "throttle_cmd", "Commanded", rate=8), num(840, 112, 176, 96, "throttle", "Throttle A", rate=8),
    num(656, 216, 176, 96, "throttle_b", "Throttle B", rate=8), num(840, 216, 176, 96, "rpm", "RPM", rate=8),
    lamp(656, 312, 360, 48, "mil", "Check engine"),
    lamp(656, 364, 360, 48, "fault_mode", "Fault mode", color=AMBER),
]

# ------------------------------------------------------------------------------------------- overheating
COOL = ("Overheating",
        "The temperature gauge climbs or the radiator fan seems late: how the coolant behaves in traffic and on "
        "the open road.",
        "A healthy engine warms up to about 85–95 °C and then holds there. Climbing in traffic but recovering "
        "when moving points to the radiator fan; climbing on the highway points to the radiator, coolant level or "
        "water pump; never reaching 80 °C points to a thermostat stuck open. The voltage dips briefly when the fan "
        "switches on.")
cool_pc = [
    chart(20, 20, 900, 260, "coolant", "Coolant (°C), last 10 min", window=600, rate=1, ymin=40, ymax=120, ref=100),
    chart(20, 290, 900, 200, "iat", "Intake air (°C), last 10 min", window=600, rate=1, ymin=0, ymax=80),
    chart(20, 500, 900, 200, "speed", "Speed (km/h), last 10 min", window=600, rate=2, ymin=0, ymax=120),
    W("dial", 940, 20, 320, 320, channel="coolant", label="Coolant", min=40, max=120, rate=1, **COOLANT),
    num(940, 360, 155, 120, "iat", "Intake air", rate=1), num(1105, 360, 155, 120, "speed", "Speed"),
    num(940, 490, 155, 120, "load", "Load"), num(1105, 490, 155, 120, "voltage", "Voltage", rate=2, **VOLTS),
    lamp(940, 620, 320, 80, "coolant", "Overheating (105 °C+)", op=">=", threshold="105", blink=True),
]
cool_hu = [
    chart(8, 8, 640, 200, "coolant", "Coolant (°C), 10 min", window=600, rate=1, ymin=40, ymax=120, ref=100),
    chart(8, 216, 640, 196, "speed", "Speed, 10 min", window=600, rate=2, ymin=0, ymax=120),
    num(656, 8, 360, 200, "coolant", "Coolant", rate=1, **COOLANT),
    num(656, 216, 176, 96, "iat", "Intake air", rate=1), num(840, 216, 176, 96, "speed", "Speed"),
    num(656, 316, 176, 96, "voltage", "Voltage", rate=2, **VOLTS), num(840, 316, 176, 96, "load", "Load"),
]

# ------------------------------------------------------------------------------------------- battery & charging
CHG = ("Battery & charging",
       "Slow cranking, dim lights, battery warnings: whether the alternator keeps the battery charged.",
       "With the engine running the voltage should sit between 13.5 and 14.8 V and barely move. Below 13.2 V the "
       "battery is not being charged (alternator, belt or wiring); above 15 V it is overcharging (regulator). With "
       "the engine off a healthy battery reads about 12.4–12.7 V.")
chg_pc = [
    W("dial", 20, 20, 420, 420, channel="voltage", label="Charging", min=11, max=16, rate=2, **VOLTS),
    chart(460, 20, 800, 300, "voltage", "Voltage (V), last 5 min", window=300, rate=2, ymin=11, ymax=15.5, ref=13.5),
    chart(460, 330, 800, 190, "rpm", "Engine RPM, last 5 min", window=300, rate=2, ymin=0, ymax=4000),
    lamp(20, 460, 420, 80, "voltage", "Not charging (below 13.2 V)", op="<", threshold="13.2", blink=True),
    lamp(20, 550, 420, 80, "voltage", "Overcharging (above 15 V)", op=">", threshold="15"),
    lamp(20, 640, 420, 60, "mil", "Check engine"),
    num(460, 530, 260, 170, "rpm", "RPM"), num(730, 530, 260, 170, "load", "Load"),
    num(1000, 530, 260, 170, "coolant", "Coolant", rate=1, **COOLANT),
]
chg_hu = [
    W("dial", 8, 8, 300, 300, channel="voltage", label="Charging", min=11, max=16, rate=2, **VOLTS),
    chart(316, 8, 700, 200, "voltage", "Voltage (V), 5 min", window=300, rate=2, ymin=11, ymax=15.5, ref=13.5),
    num(316, 216, 228, 96, "rpm", "RPM"), num(552, 216, 228, 96, "load", "Load"),
    num(788, 216, 228, 96, "coolant", "Coolant", rate=1, **COOLANT),
    lamp(316, 320, 346, 48, "voltage", "Not charging", op="<", threshold="13.2", blink=True),
    lamp(670, 320, 346, 48, "voltage", "Overcharging", op=">", threshold="15"),
]

# ------------------------------------------------------------------------------------------- fuel economy
ECO = ("Fuel economy",
       "How driving style turns into fuel use: estimated km/L and L/h with the gear, RPM and load behind them.",
       "Estimates from manifold pressure and RPM (this engine has no airflow sensor), within about ±20 %. Lower "
       "RPM in a higher gear and a gentle pedal give the best km/L. Fuel use above about 1 L/h at idle when warm "
       "is worth a look on the Lean / rich mixture layout.")
eco_pc = [
    num(20, 20, 400, 250, "kmpl", "km/L (est.)", rate=2), num(440, 20, 400, 250, "fuel_lph", "L/h (est.)", rate=2),
    num(860, 20, 400, 250, "speed", "km/h", unit=" "),
    chart(20, 290, 820, 200, "fuel_lph", "Fuel rate (L/h), last 5 min", window=300, rate=2, ymin=0, ymax=10),
    chart(20, 500, 820, 200, "speed", "Speed (km/h), last 5 min", window=300, rate=2, ymin=0, ymax=120),
    num(860, 290, 195, 200, "gear", "Gear"), num(1065, 290, 195, 200, "rpm", "RPM"),
    num(860, 500, 195, 200, "load", "Load"), num(1065, 500, 195, 200, "throttle_cmd", "Throttle"),
]
eco_hu = [
    num(8, 8, 330, 250, "kmpl", "km/L (est.)", rate=2), num(346, 8, 330, 250, "fuel_lph", "L/h (est.)", rate=2),
    num(684, 8, 332, 250, "speed", "km/h", unit=" "),
    chart(8, 266, 600, 146, "fuel_lph", "Fuel rate, 5 min", window=300, rate=2, ymin=0, ymax=10),
    num(616, 266, 196, 146, "gear", "Gear"), num(820, 266, 196, 146, "rpm", "RPM"),
]

SETS = [("drive", DRIVE, drive_pc, drive_hu), ("hesitation", HES, hes_pc, hes_hu), ("o2-test", O2T, o2_pc, o2_hu),
        ("rough-idle", IDLE, idle_pc, idle_hu), ("mixture", MIX, mix_pc, mix_hu), ("throttle", THR, thr_pc, thr_hu),
        ("overheating", COOL, cool_pc, cool_hu), ("charging", CHG, chg_pc, chg_hu), ("economy", ECO, eco_pc, eco_hu)]

ALL = {}
for key, (name, purpose, help_), pc, hu in SETS:
    ALL[key] = layout(name, "pc", purpose, help_, pc)
    ALL[f"{key}-headunit"] = layout(name, "headunit", purpose, help_, hu)
DEFAULT_PC, DEFAULT_HEADUNIT = "drive", "drive-headunit"

if __name__ == "__main__":
    OUT.mkdir(exist_ok=True)
    for f in OUT.glob("*.json"):
        if f.stem not in ALL:
            try:
                builtin = json.loads(f.read_text(encoding="utf-8")).get("builtin")
            except ValueError:
                builtin = False
            if builtin:
                f.unlink()
                print("removed", f.name)
    for key, lay in ALL.items():
        for i, w in enumerate(lay["pages"][0]["widgets"]):
            w["id"] = f"w{i}"
        (OUT / f"{key}.json").write_text(json.dumps(lay, indent=2), encoding="utf-8")
        print("wrote", f"{key}.json")
