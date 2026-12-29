/**
 * App:    Snow Depth Meter
 * Author: Claude AI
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
 * Measures snowfall from the air height (distance from the sensor to the snow surface) of an Ecowitt RF Sensor (WH54 laser
 * distance sensor) and keeps a "Snow Depth Meter" child device up to date. The child driver (snow_depth_meter_driver.groovy)
 * only holds the attributes and forwards its commands to this app: ALL the calculations live here.
 *
 * How it works
 *   * Every change of the sensor's airHeight is a reading. Surface level = -(distance), so snow shows up as the distance
 *     getting smaller.
 *       1. Smooth first: the level is the median of the last N readings (default 9), which throws away sensor bounce.
 *       2. Dead band on the smoothed level (default 3 mm): a level more than that above the reference is snow that fell
 *          (added to the totals, reference moves up); more than TWICE that below is melt/settling (reference moves down,
 *          no total changes). The drop threshold is larger so noise can't lower the reference and then be counted again
 *          as new snow.
 *       3. Each gain is logged as a ramp over the time it took to build up, so slow accumulation gives a steady snow rate
 *          instead of one spike.
 *       snowHourly  = smoothed level now - smoothed level at the top of the hour (signed - the ONLY value that shows melt)
 *       snowDaily / snowWeekly / snowMonthly / snowYearly = snow that FELL (gain only, never reduced by melt)
 *   * snowRate = the part of the recorded rises that falls in the last N minutes (default 30), scaled to one hour: in/h
 *     (mm/h). Gain only. It also includes the rise that has built up inside the dead band since the last step.
 *   * The sensor only reports when the air height changes. While it is snowing (or the filter has not caught up with the
 *     latest reading) a once-a-minute poll reads the sensor's current air height, so the filter settles and the app can see
 *     that the snow has stopped: when the smoothed level shows no new high for 10 minutes (or twice the time between the last
 *     two rises, if longer) the snow rate is set to 0 and the polling stops. A new rise starts them again.
 *   * Hourly job (top of the hour): new hour. Daily job (23:59:55): records the day in the month table and zeroes the daily
 *     total. Weekly job: zeroes the weekly total. Monthly job (1st, 00:02): the month becomes snowLastMonth and the monthly
 *     total restarts. Yearly rollover is manual (snow seasons don't end on Jan 1): "Start a new season".
 *   * The totals are kept here (app state) and shown on the child device. They can be corrected at any time with the
 *     child device's setSnow... commands, e.g. after the sensor was disturbed or the app was reinstalled.
 *   * The first reading after (re)start only sets the baselines - it is never counted as snowfall.
 */

definition(
  name: "Snow Depth Meter",
  namespace: "mircolino",
  author: "Mirco Caramori",
  description: "Measures snowfall (rate, hourly, daily, weekly, monthly, yearly) from an Ecowitt RF (WH54) laser distance sensor",
  category: "Convenience",
  iconUrl: "",
  iconX2Url: "",
  iconX3Url: "",
  singleInstance: false
)

preferences {
  page(name: "mainPage")
}

// Preferences page -----------------------------------------------------------------------------------------------------------

def mainPage() {
  dynamicPage(name: "mainPage", title: "Snow Depth Meter", install: true, uninstall: true) {

    section("Sensor") {
      input name: "rfSensor", type: "capability.sensor", title: "Distance sensor (the Ecowitt RF Sensor with the air height)", required: true, multiple: false, submitOnChange: true
      if (rfSensor && !rfSensor.hasAttribute("airHeight")) {
        paragraph "<span style='color:red'>The selected device has no airHeight attribute. Choose the Ecowitt RF Sensor that is the WH54.</span>"
      }
      input name: "deviceName", type: "text", title: "Name of the snow device this app creates", defaultValue: "Snow Depth", required: true
    }

    section("Measurement") {
      input name: "unitSystem", type: "enum", title: "System of measurement for the snow attributes", options: ["0": "Imperial (in, in/h)", "1": "Metric (mm, mm/h)"], defaultValue: "0", required: true
      input name: "snowSmoothing", type: "number", title: "Smoothing: the snow level is the median of this many readings (about this many minutes). Removes sensor bounce so the sensitivity can be small. (more = steadier but slower to react)", defaultValue: 9, range: "3..21"
      input name: "depthSensorSensitivity", type: "number", title: "Sensitivity in mm, applied to the smoothed level: a rise of this much is counted as snow. A drop has to be twice as big to be treated as melt. 3 mm works with the default smoothing; use more if false snow shows up when it is dry.", defaultValue: 3
      input name: "snowRateWindow", type: "number", title: "Snow rate window in minutes. The snow rate is the snow that fell in this window, scaled to one hour (shorter = reacts faster but jumpier; 45-60 suits light snow).", defaultValue: 30, range: "5..60"
      input name: "snowStopMinutes", type: "number", title: "Minimum minutes without a new high of the snow level after which snow is considered stopped: the snow rate is set to 0 and the polling stops. For slow snow the app automatically waits twice the time between the last two rises if that is longer.", defaultValue: 10, range: "1..30"
      input name: "weekStartDay", type: "enum", title: "Snow week starts on", options: ["SUN": "Sunday", "MON": "Monday"], defaultValue: "SUN"
      input name: "logEnable", type: "bool", title: "Enable debug logging (turns itself off after 30 minutes)", defaultValue: false
    }

    if (state.childError) {
      section("Problem") {
        paragraph "<span style='color:red'>${state.childError}</span>"
      }
    }

    if (snowChild()) {
      section("Status") {
        paragraph statusHtml()
        input name: "btnRefresh", type: "button", title: "Refresh"
      }

      section("Actions") {
        paragraph "Reset totals zeroes the daily, weekly, monthly and yearly totals and last month's total (last season's total is kept). Start a new season saves the yearly total as last season's and then zeroes everything. To correct a single total use the set commands on the snow device."
        input name: "btnResetTotals", type: "button", title: "Reset totals"
        input name: "btnNewSeason", type: "button", title: "Start a new season"
      }
    }
  }
}

void appButtonHandler(String btn) {
  switch (btn) {
  case "btnResetTotals":
    resetSnowTotals()
    break
  case "btnNewSeason":
    startNewSeason()
    break
  default:
    break
  }
}

private String statusHtml() {
  def cd = snowChild()
  if (cd == null) return ("The snow device has not been created yet.")

  Long readingT = (state.lastReadingT ?: 0) as Long
  String last = readingT ? ((now() - readingT) / 60000).toInteger() + " min ago" : "no reading yet"
  String unit = snowUnit()

  return ("<b>Air distance:</b> ${cd.currentValue('airDistance')} ${unit} (last reading ${last})<br>" +
          "<b>Snow rate:</b> ${cd.currentValue('snowRate')} ${unit}/h<br>" +
          "<b>Hour:</b> ${cd.currentValue('snowHourly')} ${unit} &nbsp; <b>Day:</b> ${cd.currentValue('snowDaily')} ${unit} &nbsp; " +
          "<b>Yesterday:</b> ${cd.currentValue('snowYesterday')} ${unit} &nbsp; <b>Week:</b> ${cd.currentValue('snowWeekly')} ${unit}<br>" +
          "<b>Month:</b> ${cd.currentValue('snowMonthly')} ${unit} &nbsp; <b>Year/season:</b> ${cd.currentValue('snowYearly')} ${unit}<br>" +
          "<b>Last month:</b> ${cd.currentValue('snowLastMonth')} ${unit} &nbsp; <b>Last season:</b> ${cd.currentValue('snowLastYear')} ${unit}<br>" +
          "<small>smoothed level ${state.levelMm} mm, reference ${state.dayRefDepth} mm</small>")
}

// Helpers --------------------------------------------------------------------------------------------------------------------

private void logError(String msg) { log.error "Snow Depth Meter: ${msg}" }
private void snowLog(String msg) { if (settings.logEnable) log.info "[snow] ${msg}" }

void logsOff() {
  log.info "Snow Depth Meter: turning off debug logging"
  app.updateSetting("logEnable", [value: false, type: "bool"])
}

private Boolean unitSystemIsMetric() { return (settings.unitSystem?.toString() == "1") }
private String snowUnit() { return unitSystemIsMetric() ? "mm" : "in" }

private BigDecimal convert_mm_to_in(BigDecimal val) { return (val / 25.4); }
private BigDecimal mmToSnowUnits(BigDecimal mm) { return unitSystemIsMetric() ? mm : convert_mm_to_in(mm) }

private BigDecimal toDec(Object v) { return (v == null) ? null : v.toString().toBigDecimal() }
private BigDecimal stateDecimal(String key) { return toDec(state[key]) }
private BigDecimal stateOrZero(String key) {
  BigDecimal v = stateDecimal(key)
  return (v == null) ? 0.0 : v
}

private BigDecimal depthThresholdMm() {
  return (settings.depthSensorSensitivity != null) ? settings.depthSensorSensitivity.toString().toBigDecimal() : 3.0
}

private Integer snowSmoothingReadings() {
  Integer n = (settings.snowSmoothing != null) ? settings.snowSmoothing.toString().toBigDecimal().intValue() : 9
  if (n < 3) n = 3
  if (n > 21) n = 21
  return (n)
}

private Integer snowRateWindowMinutes() {
  Integer w = (settings.snowRateWindow != null) ? settings.snowRateWindow.toString().toBigDecimal().intValue() : 30
  if (w < 5) w = 5
  if (w > 60) w = 60
  return (w)
}

private Integer snowStopMinutes() {
  Integer m = (settings.snowStopMinutes != null) ? settings.snowStopMinutes.toString().toBigDecimal().intValue() : 10
  if (m < 1) m = 1
  if (m > 30) m = 30
  return (m)
}

private BigDecimal median(List<BigDecimal> values) {
  List<BigDecimal> sorted = values.sort(false)
  Integer size = sorted.size()
  Integer mid = size.intdiv(2)
  if (size % 2 == 1) return (sorted[mid])
  return ((sorted[mid - 1] + sorted[mid]) / 2)
}

private Map emptyDays()   { return (1..31).collectEntries { [(it.toString()): 0.0] } }
private Map emptyMonths() { return (1..12).collectEntries { [(it.toString()): 0.0] } }

// Child device ---------------------------------------------------------------------------------------------------------------

private String childDni() { return "snowdepth-${app.id}" }

private def snowChild() { return getChildDevice(childDni()) }

private void ensureChild() {
  state.remove("childError")

  def cd = snowChild()
  String label = (settings.deviceName ?: "Snow Depth").toString()

  if (cd == null) {
    try {
      cd = addChildDevice("mircolino", "Snow Depth Meter", childDni(), [name: "Snow Depth Meter", label: label, isComponent: true])
      log.info "Snow Depth Meter: created device '${label}'"
    }
    catch (Exception e) {
      state.childError = "Unable to create the snow device. Please make sure the \"Snow Depth Meter\" driver (snow_depth_meter_driver.groovy) is installed. (${e})"
      logError(state.childError)
    }
  }
  else if (cd.label != label) {
    cd.setLabel(label)
  }
}

private void sendToChild(List events) {
  def cd = snowChild()
  if (cd != null) cd.setValues(events)
}

private void sendSnow(String attrib, BigDecimal value) {
  BigDecimal v = value.toFloat().round(1).toBigDecimal()
  sendToChild([[name: attrib, value: v, unit: snowUnit(), isStateChange: true]])
}

private void sendSnowIfChanged(String attrib, BigDecimal value) {
  BigDecimal rounded = value.toFloat().round(1).toBigDecimal()
  BigDecimal current = snowChild()?.currentValue(attrib) as BigDecimal
  if (current == null || current.compareTo(rounded) != 0) sendSnow(attrib, rounded)
}

private void sendRate(BigDecimal value) {
  sendToChild([[name: "snowRate", value: value, unit: snowUnit() + "/h", isStateChange: true]])
}

private void sendText(String attrib, String value) {
  sendToChild([[name: attrib, value: value, isStateChange: true]])
}

private void publishAll() {
  //
  // Push everything the app knows to the child device (after install/update, and after a driver change)
  //
  sendText("status", "OK")
  sendSnow("snowDaily", stateOrZero("snowDay"))
  sendSnow("snowYesterday", stateOrZero("snowYesterday"))
  sendSnow("snowWeekly", stateOrZero("snowWeek"))
  sendSnow("snowMonthly", stateOrZero("snowMonth"))
  sendSnow("snowYearly", stateOrZero("snowYear"))
  sendSnow("snowLastMonth", stateOrZero("snowLastMonth"))
  sendSnow("snowLastYear", stateOrZero("snowLastYear"))
  sendText("monthDepthStats", (state.globalDays ?: emptyDays()).toString())
  sendText("yearDepthStats", (state.globalMonths ?: emptyMonths()).toString())

  BigDecimal level = stateDecimal("levelMm")
  BigDecimal hourBase = stateDecimal("hourStartDepth")
  sendSnow("snowHourly", (level != null && hourBase != null) ? mmToSnowUnits(level - hourBase) : 0.0)

  BigDecimal rate = snowChild()?.currentValue("snowRate") as BigDecimal
  sendRate(rate == null ? 0.0 : rate)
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

  if (settings.logEnable) runIn(1800, "logsOff")

  ensureChild()

  if (state.initialized != true) {
    state.snowDay = 0.0
    state.snowWeek = 0.0
    state.snowMonth = 0.0
    state.snowYear = 0.0
    state.snowLastMonth = 0.0
    state.snowLastYear = 0.0
    state.globalDays = emptyDays()
    state.globalMonths = emptyMonths()
    state.initialized = true
  }

  scheduleJobs()

  if (rfSensor) {
    subscribe(rfSensor, "airHeight", airHeightHandler)
    snowLog("subscribed to airHeight of ${rfSensor.displayName}")
  }
  else {
    log.warn "Snow Depth Meter: choose the distance sensor"
  }

  publishAll()

  // take the current air height as a reading right away so the baselines get set
  if (rfSensor) feedCurrent()

  // resume the poll if it was snowing
  BigDecimal rate = snowChild()?.currentValue("snowRate") as BigDecimal
  if (rate != null && rate > 0) runIn(60, "pollSnow")
}

private void scheduleJobs() {
  String dow = (settings.weekStartDay ?: "SUN").toString()

  schedule("0 0 * ? * * *", "storeHourly")                          // top of every hour: start a new hour
  schedule("55 59 23 ? * * *", "storeDaily")                        // every day at 23:59:55
  schedule("0 1 0 ? * ${dow} *".toString(), "storeWeekly")          // first day of the week at 00:01
  schedule("0 2 0 1 * ? *", "storeMonthly")                         // 1st of the month at 00:02
  snowLog("jobs scheduled (week starts ${dow})")
}

// Readings -------------------------------------------------------------------------------------------------------------------

void airHeightHandler(evt) {
  BigDecimal value = null
  try { value = (evt.value == null) ? null : evt.value.toString().toBigDecimal() } catch (Exception ignored) { value = null }

  if (value == null) {
    log.warn "Snow Depth Meter: ignoring non-numeric airHeight '${evt.value}'"
    return
  }

  state.lastReadingT = now()
  processDistance(value, evt.unit, true)
}

private void feedCurrent() {
  def st = rfSensor?.currentState("airHeight")
  if (st == null || st.value == null) {
    snowLog("no airHeight value available yet")
    return
  }

  BigDecimal value = null
  try { value = st.value.toString().toBigDecimal() } catch (Exception ignored) { value = null }
  if (value == null) return

  processDistance(value, st.unit, false)
}

void manualDistance(BigDecimal distance) {
  //
  // Called by the snow device's setDistance command: a distance in inches (mm if metric), for testing
  //
  if (distance == null || distance < 0) {
    logError("manualDistance: invalid distance ${distance}")
    return
  }

  state.lastReadingT = now()
  processDistance(distance, unitSystemIsMetric() ? "mm" : "in", true)
}

private void processDistance(BigDecimal value, String unit, Boolean publishDistance) {
  try {
    // the sensor reports inches (imperial) or mm (metric); anything else is treated as inches
    BigDecimal mm = (unit == "mm") ? value : value * 25.4

    if (publishDistance) {
      BigDecimal shown = mmToSnowUnits(mm).toFloat().round(unitSystemIsMetric() ? 1 : 2).toBigDecimal()
      BigDecimal current = snowChild()?.currentValue("airDistance") as BigDecimal
      if (current == null || current.compareTo(shown) != 0) sendToChild([[name: "airDistance", value: shown, unit: snowUnit()]])
      sendText("lastUpdate", new Date().format('MM/dd/yyyy h:mm a', location.timeZone))
    }

    snowLog("airHeight ${value} ${unit ?: 'in'} = ${mm} mm")

    // surface level = -(distance): only differences between levels are ever used
    updateSnowLive(mm.negate())
  }
  catch (Exception e) {
    logError("Exception in processDistance(): ${e}")
  }
}

// Snow calculations ----------------------------------------------------------------------------------------------------------

private void addGain(BigDecimal gain) {
  // snow that fell goes into every running total
  ["snowDay", "snowWeek", "snowMonth", "snowYear"].each { state[it] = stateOrZero(it) + gain }
}

private void updateSnowLive(BigDecimal nowMm) {
  //
  // Called on every reading - updates ALL the snow attributes live (see the description at the top of the file)
  //
  Long nowT = now()
  state.latestDepthMm = nowMm

  // 1. smoothed level
  Integer n = snowSmoothingReadings()
  List<BigDecimal> buf = ((state.recent ?: []) as List).collect { toDec(it) }
  buf.add(nowMm)
  while (buf.size() > n) buf.remove(0)
  state.recent = buf.collect { it.toString() }

  BigDecimal level = median(buf)
  state.levelMm = level

  // baselines (the first reading only sets them)
  BigDecimal ref = stateDecimal("dayRefDepth")
  if (ref == null) {
    snowLog("no reference level yet, using ${level} mm")
    state.dayRefDepth = level
    state.lastAtRefT = nowT
    state.peakMm = level
    ref = level
  }

  BigDecimal hourBase = stateDecimal("hourStartDepth")
  if (hourBase == null) { state.hourStartDepth = level; hourBase = level }

  BigDecimal peak = stateDecimal("peakMm")
  if (peak == null) peak = level
  BigDecimal threshold = depthThresholdMm()
  BigDecimal diffMm = level - ref

  // the level is at/below the reference: any rise that follows starts from here
  if (diffMm <= 0) state.lastAtRefT = nowT

  // a new high of the smoothed level (1 mm above the previous one) means snow is still falling
  if (level >= peak + 1.0) {
    peak = level
    state.peakMm = level
    state.lastEvidenceT = nowT
  }

  // 2. dead band
  if (diffMm >= threshold) {
    Long t0 = (state.lastAtRefT ?: nowT) as Long
    Long minSpan = n * 60000L
    if (nowT - t0 < minSpan) t0 = nowT - minSpan

    addGain(mmToSnowUnits(diffMm))
    recordGainForRate(diffMm, t0, nowT)

    // time between accepted rises: how long to wait for the next one before deciding the snow has stopped
    Long lastCross = state.lastCrossT as Long
    state.intervalMs = (lastCross != null && (nowT - lastCross) <= 10800000L) ? (nowT - lastCross) : (nowT - t0)
    state.lastCrossT = nowT

    state.dayRefDepth = level
    state.lastAtRefT = nowT
    state.lastEvidenceT = nowT
    if (level > peak) state.peakMm = level
    snowLog("rise ${diffMm} mm (level ${ref} -> ${level}, over ${((nowT - t0) / 60000).toInteger()} min): gain, today so far ${stateOrZero('snowDay')}")
  }
  else if (diffMm <= -(threshold * 2)) {
    state.dayRefDepth = level
    state.lastAtRefT = nowT
    state.peakMm = level
    snowLog("drop ${diffMm} mm (level ${ref} -> ${level}): melt/settling - reference lowered, no total changed")
  }
  else {
    snowLog("raw ${nowMm} mm, level ${level} mm (${buf.size()} readings), ${diffMm} mm from the reference ${ref} mm: inside the dead band")
  }

  // hourly: net change of the smoothed level since the top of the hour (signed, display only)
  sendSnowIfChanged("snowHourly", mmToSnowUnits(level - hourBase))

  sendSnowIfChanged("snowDaily", stateOrZero("snowDay"))
  sendSnowIfChanged("snowWeekly", stateOrZero("snowWeek"))
  sendSnowIfChanged("snowMonthly", stateOrZero("snowMonth"))
  sendSnowIfChanged("snowYearly", stateOrZero("snowYear"))

  updateSnowRate()

  // if the smoothed level has not caught up with the latest reading yet, poll so the filter keeps settling
  if (level.compareTo(nowMm) != 0) runIn(60, "pollSnow")
}

// ------------------------------------------------------------

private void recordGainForRate(BigDecimal gainMm, Long fromT, Long toT) {
  //
  // Remember each accepted rise as a ramp: gainMm fell evenly between fromT and toT
  //
  List entries = (state.gainLog ?: []) as List
  entries.add([t0: fromT, t1: toT, mm: gainMm.toString()])
  state.gainLog = entries
}

private BigDecimal rampShare(Long t0, Long t1, Long cutoff) {
  // the part (0..1) of a ramp that falls inside the rate window (which starts at "cutoff")
  if (t1 < cutoff) return (0.0)
  if (t1 > t0 && t0 < cutoff) return ((t1 - cutoff).toBigDecimal() / (t1 - t0).toBigDecimal())
  return (1.0)
}

private void updateSnowRate() {
  //
  // Recalculated on every reading AND by the once-a-minute poll while it is snowing.
  //
  //   snowRate = snow that fell in the last N minutes (the rate window), scaled to one hour. Every recorded rise is a ramp
  //   over the time it took to build up, so only the part of the ramp inside the window counts. On top of that comes the
  //   rise that has built up since the last accepted one but is still inside the dead band, so the rate follows slow
  //   accumulation between the steps. Gain only, never negative.
  //
  //   Snow stopped: when the smoothed level shows no new high for a while the snow rate is set to 0, the recorded rises
  //   are forgotten and the polling stops. "A while" is the "stop" preference (default 10 min) or twice the time between
  //   the last two accepted rises, whichever is longer. A new rise starts the rate and the polling again.
  //
  Integer window = snowRateWindowMinutes()
  Long nowT = now()
  Long cutoff = nowT - (window * 60000L)

  BigDecimal windowMm = 0.0
  List kept = []

  ((state.gainLog ?: []) as List).each {
    Long t1 = ((it.t1 ?: it.t) as Long)
    Long t0 = ((it.t0 ?: t1) as Long)
    if (t1 < cutoff) return

    windowMm += toDec(it.mm) * rampShare(t0, t1, cutoff)
    kept.add(it)
  }

  // rise since the last accepted one that is still inside the dead band: only inside an active snow episode
  BigDecimal level = stateDecimal("levelMm")
  BigDecimal ref = stateDecimal("dayRefDepth")
  if (!kept.isEmpty() && level != null && ref != null && level > ref) {
    Long t0 = (state.lastAtRefT ?: nowT) as Long
    Long minSpan = snowSmoothingReadings() * 60000L
    if (nowT - t0 < minSpan) t0 = nowT - minSpan
    windowMm += (level - ref) * rampShare(t0, nowT, cutoff)
  }

  BigDecimal perHour = mmToSnowUnits(windowMm) * (60.0 / window)
  BigDecimal rounded = perHour.toFloat().round(2).toBigDecimal()

  Long lastSign = (state.lastEvidenceT ?: 0) as Long
  Long allowance = Math.max(snowStopMinutes() * 60000L, 2L * ((state.intervalMs ?: 0) as Long))

  if (rounded > 0 && (nowT - lastSign) >= (allowance - 5000L)) {
    snowLog("rate: no new high for ${((nowT - lastSign) / 60000).toInteger()} min - snow has stopped, rate set to 0")
    kept = []
    rounded = 0.0
    state.remove("lastCrossT")
    state.remove("intervalMs")
  }

  state.gainLog = kept

  snowLog("rate: ${kept.size()} rise(s) reaching into the last ${window} min = ${windowMm.toFloat().round(2)} mm -> ${rounded} ${snowUnit()}/h")

  BigDecimal current = snowChild()?.currentValue("snowRate") as BigDecimal
  if (current == null || current.compareTo(rounded) != 0) sendRate(rounded)

  // keep polling every minute while it is snowing; the poll stops by itself once the rate is 0
  if (rounded > 0) runIn(60, "pollSnow")
}

void pollSnow() {
  //
  // Once-a-minute poll, running while it is snowing (rate above zero) and while the smoothed level has not yet caught up
  // with the latest reading. The sensor only reports when the air height changes, so when nothing changes nothing else
  // would call us.
  //   - If no reading arrived in the last minute and the sensor is still alive (it has reported something in the last
  //     10 minutes), the sensor's current air height is read and used as a reading.
  //   - Otherwise only the rate is recalculated.
  //
  try {
    Long age = now() - ((state.lastReadingT ?: 0) as Long)

    Boolean alive = true
    Date last = rfSensor?.getLastActivity()
    if (last != null && (now() - last.getTime()) > 600000L) alive = false

    if (rfSensor != null && age >= 55000L && alive) {
      snowLog("poll: no new reading for ${(age / 1000).toInteger()} s - reading the sensor's current air height")
      feedCurrent()
    }
    else {
      snowLog("poll: recalculating the snow rate")
      updateSnowRate()
    }
  }
  catch (Exception e) {
    logError("Exception in pollSnow(): ${e}")
  }
}

// Period jobs ----------------------------------------------------------------------------------------------------------------

void storeHourly() {
  //
  // Top of the hour: start a new hour from the current smoothed level
  //
  snowLog("new hour")

  BigDecimal level = stateDecimal("levelMm")
  if (level == null) level = stateDecimal("dayRefDepth")
  if (level == null) level = stateDecimal("latestDepthMm")
  if (level == null) {
    log.warn "Snow Depth Meter: hourly - no distance received yet"
    return
  }

  state.hourStartDepth = level
  sendSnow("snowHourly", 0.0)
}

void storeDaily() {
  //
  // End of the day: record the day in the month table, then start a new day
  //
  snowLog("new day")

  String day = new Date().format("dd", location.timeZone).toInteger().toString()
  Map days = state.globalDays ?: emptyDays()
  days[day] = stateOrZero("snowDay").toFloat().round(1).toBigDecimal()
  state.globalDays = days

  state.snowYesterday = stateOrZero("snowDay")
  sendSnow("snowYesterday", stateOrZero("snowYesterday"))

  state.snowDay = 0.0
  sendSnow("snowDaily", 0.0)
  sendText("monthDepthStats", days.toString())
}

void storeWeekly() {
  snowLog("new week")
  state.snowWeek = 0.0
  sendSnow("snowWeekly", 0.0)
}

void storeMonthly() {
  //
  // Runs on the 1st of the month: the month that just ended becomes snowLastMonth
  //
  snowLog("new month")

  Integer thisMonth = new Date().format("M", location.timeZone).toInteger()
  Integer lastMonth = (thisMonth == 1) ? 12 : thisMonth - 1

  BigDecimal total = stateOrZero("snowMonth").toFloat().round(1).toBigDecimal()

  Map months = state.globalMonths ?: emptyMonths()
  months[lastMonth.toString()] = total
  state.globalMonths = months
  state.snowLastMonth = total

  log.info "Snow Depth Meter: month ${lastMonth} total ${total} ${snowUnit()}"

  sendSnow("snowLastMonth", total)
  sendText("yearDepthStats", months.toString())

  // start the new month
  state.globalDays = emptyDays()
  state.snowMonth = 0.0
  sendSnow("snowMonthly", 0.0)
  sendText("monthDepthStats", state.globalDays.toString())
}

// Commands (called by the snow device) ---------------------------------------------------------------------------------------

void setTotal(String attribute, BigDecimal value) {
  //
  // Correct one total directly (the child's setSnow... commands). Values are in inches (mm if metric).
  //
  Map keys = [snowDaily: "snowDay", snowYesterday: "snowYesterday", snowWeekly: "snowWeek", snowMonthly: "snowMonth", snowYearly: "snowYear",
              snowLastMonth: "snowLastMonth", snowLastYear: "snowLastYear"]

  String key = keys[attribute]
  if (key == null) {
    logError("setTotal: unknown total '${attribute}'")
    return
  }
  if (value == null || value < 0) {
    logError("setTotal: ${attribute} must be zero or more (got ${value})")
    return
  }

  BigDecimal v = value.toFloat().round(2).toBigDecimal()
  state[key] = v
  log.info "Snow Depth Meter: ${attribute} set to ${v} ${snowUnit()}"
  sendSnow(attribute, v)
}

void resetSnowTotals() {
  //
  // Zero the daily/weekly/monthly/yearly totals, last month's total, the rate and the day/month tables.
  // The reference levels are deliberately NOT cleared, otherwise the whole snowpack would be counted as new snow on the next
  // reading. Last season's total is left alone.
  //
  log.info "Snow Depth Meter: resetting the snow totals (last season's total is kept)"

  state.snowDay = 0.0
  state.snowYesterday = 0.0
  state.snowWeek = 0.0
  state.snowMonth = 0.0
  state.snowYear = 0.0
  state.snowLastMonth = 0.0
  state.globalDays = emptyDays()
  state.globalMonths = emptyMonths()

  clearRateState()

  BigDecimal keep = stateDecimal("levelMm")
  if (keep == null) keep = stateDecimal("latestDepthMm")
  if (keep != null) {
    state.dayRefDepth = keep
    state.hourStartDepth = keep
    state.peakMm = keep
  }

  publishAll()
  sendRate(0.0)
  sendSnow("snowHourly", 0.0)
}

void startNewSeason() {
  //
  // Manual yearly rollover: the running total becomes last season's, then everything starts again from zero
  //
  log.info "Snow Depth Meter: starting a new season"

  BigDecimal total = stateOrZero("snowYear")
  resetSnowTotals()

  state.snowLastYear = total
  sendSnow("snowLastYear", total)
}

private void clearRateState() {
  ["gainLog", "lastEvidenceT", "lastCrossT", "intervalMs"].each { state.remove(it) }
  state.lastAtRefT = now()
}

void logStatus() {
  //
  // Called by the snow device's snowStatus command
  //
  log.warn "---- Snow Depth Meter status ----"
  log.info "sensor: ${rfSensor?.displayName} | system: ${unitSystemIsMetric() ? 'metric' : 'imperial'} | smoothing: ${snowSmoothingReadings()} readings | sensitivity: ${depthThresholdMm()} mm | rate window: ${snowRateWindowMinutes()} min | stop after: ${snowStopMinutes()} min | week starts: ${settings.weekStartDay ?: 'SUN'}"
  log.info "last reading: ${state.lastReadingT ? ((now() - (state.lastReadingT as Long)) / 1000).toInteger() + ' s ago' : 'never'} | latest raw level ${state.latestDepthMm} mm | smoothed level ${state.levelMm} mm (readings: ${state.recent}) | reference ${state.dayRefDepth} mm | hour start ${state.hourStartDepth} mm"
  log.info "highest level ${state.peakMm} mm | last new high: ${state.lastEvidenceT ? ((now() - (state.lastEvidenceT as Long)) / 60000).toInteger() + ' min ago' : 'none'} | time between the last rises: ${state.intervalMs ? ((state.intervalMs as Long) / 60000).toInteger() + ' min' : 'n/a'}"
  log.info "totals (${snowUnit()}): day ${state.snowDay} | yesterday ${state.snowYesterday} | week ${state.snowWeek} | month ${state.snowMonth} | year ${state.snowYear} | last month ${state.snowLastMonth} | last season ${state.snowLastYear}"

  if (state.latestDepthMm == null) log.warn "No air height reading has been received yet."
}

// EOF ------------------------------------------------------------------------------------------------------------------------