// Generic (SAE J2012) descriptions for common powertrain codes. Manufacturer codes (P1xxx, P3xxx, U1xxx...) are
// carmaker-specific; for those, and for any code not listed, the page says so and the service manual has the answer.
const P = {
  P0010: 'Camshaft position actuator circuit (bank 1)', P0011: 'Camshaft timing over-advanced (bank 1)',
  P0012: 'Camshaft timing over-retarded (bank 1)', P0016: 'Crankshaft / camshaft position correlation (bank 1)',
  P0030: 'O2 sensor heater control circuit (bank 1 sensor 1)', P0036: 'O2 sensor heater control circuit (bank 1 sensor 2)',
  P0100: 'Mass air flow circuit', P0101: 'Mass air flow circuit range / performance', P0102: 'Mass air flow circuit low',
  P0103: 'Mass air flow circuit high', P0105: 'Manifold pressure / barometric pressure circuit',
  P0106: 'Manifold pressure circuit range / performance', P0107: 'Manifold pressure circuit low', P0108: 'Manifold pressure circuit high',
  P0110: 'Intake air temperature circuit', P0112: 'Intake air temperature circuit low', P0113: 'Intake air temperature circuit high',
  P0115: 'Engine coolant temperature circuit', P0116: 'Engine coolant temperature circuit range / performance',
  P0117: 'Engine coolant temperature circuit low', P0118: 'Engine coolant temperature circuit high',
  P0120: 'Throttle / pedal position sensor A circuit', P0121: 'Throttle / pedal position sensor A range / performance',
  P0122: 'Throttle / pedal position sensor A circuit low', P0123: 'Throttle / pedal position sensor A circuit high',
  P0125: 'Insufficient coolant temperature for closed-loop fuel control', P0128: 'Coolant thermostat (below regulating temperature)',
  P0130: 'O2 sensor circuit (bank 1 sensor 1)', P0131: 'O2 sensor circuit low voltage (bank 1 sensor 1)',
  P0132: 'O2 sensor circuit high voltage (bank 1 sensor 1)', P0133: 'O2 sensor circuit slow response (bank 1 sensor 1)',
  P0134: 'O2 sensor circuit no activity detected (bank 1 sensor 1)', P0135: 'O2 sensor heater circuit (bank 1 sensor 1)',
  P0136: 'O2 sensor circuit (bank 1 sensor 2)', P0137: 'O2 sensor circuit low voltage (bank 1 sensor 2)',
  P0138: 'O2 sensor circuit high voltage (bank 1 sensor 2)', P0139: 'O2 sensor circuit slow response (bank 1 sensor 2)',
  P0140: 'O2 sensor circuit no activity detected (bank 1 sensor 2)', P0141: 'O2 sensor heater circuit (bank 1 sensor 2)',
  P0171: 'System too lean (bank 1)', P0172: 'System too rich (bank 1)',
  P0201: 'Injector circuit, cylinder 1', P0202: 'Injector circuit, cylinder 2', P0203: 'Injector circuit, cylinder 3',
  P0204: 'Injector circuit, cylinder 4', P0217: 'Engine over-temperature condition',
  P0220: 'Throttle / pedal position sensor B circuit', P0222: 'Throttle / pedal position sensor B circuit low',
  P0223: 'Throttle / pedal position sensor B circuit high',
  P0300: 'Random / multiple cylinder misfire detected', P0301: 'Cylinder 1 misfire detected', P0302: 'Cylinder 2 misfire detected',
  P0303: 'Cylinder 3 misfire detected', P0304: 'Cylinder 4 misfire detected',
  P0325: 'Knock sensor 1 circuit (bank 1)', P0327: 'Knock sensor 1 circuit low (bank 1)', P0328: 'Knock sensor 1 circuit high (bank 1)',
  P0335: 'Crankshaft position sensor A circuit', P0336: 'Crankshaft position sensor A range / performance',
  P0340: 'Camshaft position sensor A circuit (bank 1)', P0341: 'Camshaft position sensor A range / performance (bank 1)',
  P0351: 'Ignition coil A primary / secondary circuit', P0352: 'Ignition coil B primary / secondary circuit',
  P0353: 'Ignition coil C primary / secondary circuit', P0354: 'Ignition coil D primary / secondary circuit',
  P0400: 'Exhaust gas recirculation flow', P0420: 'Catalyst system efficiency below threshold (bank 1)',
  P0440: 'Evaporative emission system', P0441: 'Evaporative emission system incorrect purge flow',
  P0442: 'Evaporative emission system leak detected (small leak)', P0443: 'Evaporative emission purge control valve circuit',
  P0455: 'Evaporative emission system leak detected (large leak)', P0456: 'Evaporative emission system leak detected (very small leak)',
  P0480: 'Cooling fan 1 control circuit', P0500: 'Vehicle speed sensor A', P0505: 'Idle air control system',
  P0506: 'Idle air control system rpm lower than expected', P0507: 'Idle air control system rpm higher than expected',
  P0560: 'System voltage', P0562: 'System voltage low', P0563: 'System voltage high',
  P0600: 'Serial communication link', P0601: 'Internal control module memory checksum error',
  P0606: 'Control module processor', P0638: 'Throttle actuator control range / performance (bank 1)',
  P0700: 'Transmission control system (MIL request)', P2101: 'Throttle actuator control motor circuit range / performance',
  P2135: 'Throttle / pedal position sensor A / B voltage correlation', P2138: 'Pedal position sensor D / E voltage correlation',
  P2195: 'O2 sensor signal biased / stuck lean (bank 1 sensor 1)', P2196: 'O2 sensor signal biased / stuck rich (bank 1 sensor 1)',
  U0100: 'Lost communication with ECM / PCM A', U0101: 'Lost communication with TCM', U0121: 'Lost communication with ABS control module',
  U0140: 'Lost communication with body control module',
};

export function describeDtc(code) {
  if (P[code]) return {text: P[code], generic: true};
  const sys = {P: 'Powertrain', B: 'Body', C: 'Chassis', U: 'Network'}[code[0]] || 'Unknown system';
  const maker = /^(P1|P3[0-3]|B1|B2|C1|C2|U1|U2)/.test(code);
  return {text: `${sys} code${maker ? ' defined by the carmaker' : ''}: see the service manual`, generic: false};
}
