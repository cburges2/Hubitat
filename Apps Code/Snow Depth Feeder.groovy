/**
 * App:    Snow Depth Feeder
 * Author: Mirco Caramori
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at:
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed
 * on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License
 * for the specific language governing permissions and limitations under the License.
 *
 * Feeds the air height of an "Ecowitt RF Sensor" (WH54 laser distance sensor) into a "Snow Depth Measurement" virtual
 * device: every time the sensor's airHeight attribute changes the app calls the virtual device's setDistance command.
 *
 * The air height is converted to the unit the Snow Depth Measurement device is set to receive (its "Unit of the distance
 * sent to setDistance" preference), so the sensor can report inches or millimeters.
 */

definition(
  name: "Snow Depth Feeder",
  namespace: "mircolino",
  author: "Mirco Caramori",
  description: "Sends the air height of an Ecowitt RF (WH54) sensor to a Snow Depth Measurement device",
  category: "Convenience",
  iconUrl: "",
  iconX2Url: "",
  iconX3Url: "",
  singleInstance: false
)

preferences {
  page(name: "mainPage")
}

def mainPage() {
  dynamicPage(name: "mainPage", title: "Snow Depth Feeder", install: true, uninstall: true) {
    section("Devices") {
      input name: "rfSensor", type: "capability.sensor", title: "Distance sensor (Ecowitt RF Sensor with the air height)", required: true, multiple: false, submitOnChange: true
      input name: "snowDevice", type: "capability.sensor", title: "Snow Depth Measurement device", required: true, multiple: false, submitOnChange: true

      if (rfSensor && !rfSensor.hasAttribute("airHeight")) {
        paragraph "<span style='color:red'>The selected sensor has no airHeight attribute. Choose the Ecowitt RF Sensor that is the WH54.</span>"
      }
      if (snowDevice && !snowDevice.hasCommand("setDistance")) {
        paragraph "<span style='color:red'>The selected device has no setDistance command. Choose the Snow Depth Measurement device.</span>"
      }
    }

    section("Options") {
      input name: "snowUnit", type: "enum", title: "Unit selected on the Snow Depth Measurement device (\"Unit of the distance sent to setDistance\")", options: ["in": "Inches", "mm": "Millimeters", "cm": "Centimeters"], defaultValue: "in", required: true
      input name: "heartbeat", type: "bool", title: "Also resend the current air height every minute when it has not changed", description: "Needed so the snow rate falls back to 0 and a drop can be confirmed when the air height stops changing", defaultValue: true
      input name: "logEnable", type: "bool", title: "Enable debug logging", defaultValue: false
    }
  }
}

// Lifecycle ------------------------------------------------------------------------------------------------------------------

void installed() {
  initialize()
}

void updated() {
  initialize()
}

void uninstalled() {
  unsubscribe()
  unschedule()
}

private void initialize() {
  unsubscribe()
  unschedule()

  if (!rfSensor || !snowDevice) {
    log.warn "Snow Depth Feeder: choose both devices"
    return
  }

  subscribe(rfSensor, "airHeight", airHeightHandler)

  if (heartbeat != false) runEvery1Minute("heartbeatHandler")

  logDebug("subscribed to airHeight of ${rfSensor.displayName}, feeding ${snowDevice.displayName}")

  // send the current value now so the snow device has its starting baseline
  sendCurrent()
}

// Handlers -------------------------------------------------------------------------------------------------------------------

void airHeightHandler(evt) {
  BigDecimal value = null
  try { value = (evt.value == null) ? null : evt.value.toString().toBigDecimal() } catch (Exception ignored) { value = null }

  if (value == null) {
    log.warn "Snow Depth Feeder: ignoring non-numeric airHeight '${evt.value}'"
    return
  }

  feed(value, evt.unit)
}

void heartbeatHandler() {
  // only resend when no new value arrived in the last minute (the sensor only sends an event when the value changes)
  Long last = (state.lastSent ?: 0) as Long
  if (now() - last < 55000L) return

  sendCurrent()
}

private void sendCurrent() {
  def st = rfSensor?.currentState("airHeight")
  if (st == null || st.value == null) {
    logDebug("no airHeight value available yet")
    return
  }

  BigDecimal value = null
  try { value = st.value.toString().toBigDecimal() } catch (Exception ignored) { value = null }
  if (value == null) return

  feed(value, st.unit)
}

// Feeding --------------------------------------------------------------------------------------------------------------------

private void feed(BigDecimal value, String unit) {
  // the sensor reports inches (imperial) or mm (metric); anything else is treated as inches
  BigDecimal mm = (unit == "mm") ? value : value * 25.4

  BigDecimal out
  switch (snowUnit) {
  case "mm":
    out = mm
    break
  case "cm":
    out = mm / 10
    break
  default:
    out = mm / 25.4
  }

  out = out.toFloat().round(3).toBigDecimal()

  logDebug("airHeight ${value} ${unit ?: 'in'} -> setDistance(${out}) [${snowUnit ?: 'in'}]")

  state.lastSent = now()
  snowDevice.setDistance(out)
}

private void logDebug(String msg) {
  if (logEnable) log.debug "Snow Depth Feeder: ${msg}"
}

// EOF ------------------------------------------------------------------------------------------------------------------------