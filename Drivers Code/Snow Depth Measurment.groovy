/**
 * Driver:     Snow Depth Measurement (virtual device)
 * Author:     Mirco Caramori (snow logic written for the WH54 / LDS01 laser distance sensor)
 * Repository: https://github.com/mircolino/ecowitt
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
 * Change Log:
 *
 * V. 1.0: 11/2026 - Split out of the Ecowitt RF Sensor driver. This virtual device is fed a distance (sensor to snow surface) by
 *           the setDistance command (e.g. from a Rule Machine rule triggered by the Ecowitt sensor's airHeight attribute)
 *           and does all the snowfall measuring and statistics:
 *             - snowHourly: net change this hour, signed (the ONLY value that goes negative, to show melt/settling)
 *             - snowRate: in/h (mm/h) the snow is falling, over a rolling window
 *             - snowDaily / snowWeekly / snowMonthly / snowYearly: snow that FELL (gain only, never reduced)
 *             - snowLastMonth / snowLastYear and per-day / per-month tables
 * V 1.1:  12/14/26 - X minutes without new snow sets snowRate to 0 and stops the polling
              when no rise has been seen for X minutes, snowRate is set to 0 and the recorded rises are forgotten. The polling stops, so nothing runs while it's dry. 
              in practice that is about 3 to 4 minutes after the last confirmed rise.
              Restart: the next confirmed rise starts the rate and the polling again.
              New preference: "Minutes without new snow after which snow is considered stopped" (default 3, range 1 to 30).
 */

metadata {
  definition(name: "Snow Depth Measurement", namespace: "mircolino", author: "Mirco Caramori") {
    capability "Sensor";

    attribute "airDistance", "number"                          // distance from the sensor to the snow surface: in (mm if metric)

    attribute "snowHourly", "number"                           // in (mm if metric) - net change this hour, signed: negative = melt/settling (display only, never applied to totals)
    attribute "snowRate", "number"                             // in/h (mm/h if metric) - how fast snow is falling now (gain only, never negative)
    attribute "snowDaily", "number"                            // in (mm if metric) - snow that fell today (gain only, never negative)
    attribute "snowWeekly", "number"                           // in (mm if metric) - snow that fell this week (never reduced)
    attribute "snowMonthly", "number"                          // in (mm if metric) - snow that fell this month (never reduced)
    attribute "snowYearly", "number"                           // in (mm if metric) - snow that fell this season/year (never reduced)
    attribute "snowLastMonth", "number"
    attribute "snowLastYear", "number"
    attribute "monthDepthStats", "string"                      // snow that fell on each day of the current month
    attribute "yearDepthStats", "string"                       // snow that fell in each month

    attribute "lastUpdate", "string"                           // last time a distance was received
    attribute "status", "string"

    command "setDistance", [[name: "Distance*", type: "NUMBER", description: "Distance from the sensor to the snow surface, in the unit selected in the preferences (default inches)"]]
    command "resetSnowTotals"
    command "accumulateAndResetYearlyTotals"
    command "snowStatus"
  }

  preferences {
    input(name: "distanceUnit", type: "enum", title: "Unit of the distance sent to setDistance", options: ["in": "Inches", "mm": "Millimeters", "cm": "Centimeters"], defaultValue: "in", required: true)
    input(name: "unitSystem", type: "enum", title: "System of measurement for the snow attributes", options: ["0": "Imperial (in, in/h)", "1": "Metric (mm, mm/h)"], defaultValue: "0", required: true)
    input(name: "depthSensorSensitivity", type: "number", title: "Sensitivity in mm. Changes below this threshold are ignored (the sensor fluctuates up to ~4 mm).", defaultValue: 5)
    input(name: "snowRateWindow", type: "number", title: "Snow rate window in minutes. The snow rate is the snow that fell in this window, scaled to one hour (shorter = reacts faster but jumpier).", defaultValue: 30, range: "5..60")
    input(name: "snowStopMinutes", type: "number", title: "Minutes without new snow after which snow is considered stopped: the snow rate is set to 0 and the polling stops.", defaultValue: 3, range: "1..30")
    input(name: "weekStartDay", type: "enum", title: "Snow week starts on", options: ["SUN": "Sunday", "MON": "Monday"], defaultValue: "SUN")
    input(name: "debug", type: "bool", title: "Enable debug logging (turns itself off after 30 minutes)", defaultValue: false)
  }
}

import java.time.LocalDate

/*
 * How it works
 *   * Every setDistance call updates all the snow attributes live (updateSnowLive). Surface level = -(distance), so snow
 *     shows up as the distance getting smaller. Details:
 *       snowHourly  = confirmed level now - confirmed level at the top of the hour (signed - the ONLY value that shows melt; never applied to totals)
 *       snowDaily   = snow that fell today (gain only)
 *       snowWeekly/Monthly/Yearly = snow that fell in completed days + today's gain so far (never reduced)
 *     Everything works on a confirmed reference level that only moves when TWO CONSECUTIVE readings both moved more than the
 *     sensitivity in the same direction (a rise is added as snowfall, a drop lowers the reference without changing any
 *     total). A reading that moves the other way, or comes back within the sensitivity, cancels the pending change, so
 *     sensor bounce (up/down/up) never registers. Changes smaller than the sensitivity are ignored.
 *   * snowRate = snow that fell in the last N minutes (preference, default 30) scaled to one hour: in/h (mm/h). Gain only, so
 *     never negative. The sensor only reports when the distance changes, so while it is snowing (or a change is waiting for
 *     confirmation) a once-a-minute poll (pollSnow) recalculates it, and re-applies the unchanged distance as a reading if the
 *     feed is quiet. When no rise has been seen for 3 minutes (preference) snow has stopped: the rate is set to 0 and the
 *     polling stops. A new rise starts them again.
 *   * Hourly job (top of the hour): starts a new hour from the latest level, snowHourly -> 0.
 *   * Daily job (23:59:55): adds today's gain to the week/month/year totals and the day table, starts a new day.
 *   * Weekly job resets the weekly total at the start of the week, monthly job rolls the month into snowLastMonth.
 *   * The first reading after (re)start only sets the baselines - it is never counted as snowfall.
 *   * Yearly rollover is manual (snow seasons don't end on Jan 1): run accumulateAndResetYearlyTotals.
 *   Accumulators and attributes are in inches (mm when metric).
 *
 * State variables (all levels stored in mm, accumulators in display units: in, or mm if metric):
 *   latestDepthMm     latest surface level (mm) = -(distance)
 *   hourStartDepth    confirmed surface level (mm) at the top of the current hour
 *   dayRefDepth       confirmed reference surface level (mm): moves only when a change is confirmed by two consecutive readings
 *   pendingDir        "up" or "down" when one reading moved beyond the sensitivity and a second is needed to confirm it
 *   pendingMm         surface level (mm) of that first reading
 *   dayGain           today's snowfall so far (display units, gain only)
 *   gainLog           recent confirmed rises [t: epoch ms, mm: rise] used for snowRate (pruned to the rate window)
 *   lastReadingT      epoch ms of the last distance received by setDistance (used by the poll)
 *   lastRiseT         epoch ms of the last reading that moved up beyond the sensitivity (snow falling), used to detect "stopped"
 *   currentWeekDepth / currentMonthDepth / currentYearDepth   accumulated new snow of COMPLETED days (live value = this + dayGain)
 *   globalDays        map "1".."31" -> new snow for that day of the current month
 *   globalMonths      map "1".."12" -> new snow for that month
 */

// Helpers --------------------------------------------------------------------------------------------------------------------

private void logError(String str) { log.error(str); }
private void logInfo(String str) { log.info(str); }
private void logDebug(String str) { if (settings.debug) log.debug(str); }
private void snowLog(String msg) { if (settings.debug) log.info "[snow] ${msg}" }

void logsOff() {
  log.info "Turning off debug logging"
  device.updateSetting("debug", [value: false, type: "bool"])
}

private Boolean unitSystemIsMetric() { return (settings.unitSystem?.toString() == "1") }

private BigDecimal convert_in_to_mm(BigDecimal val) { return (val * 25.4); }
private BigDecimal convert_mm_to_in(BigDecimal val) { return (val / 25.4); }

private BigDecimal toDec(Object v) { return (v == null) ? null : v.toString().toBigDecimal() }

private BigDecimal stateDecimal(String key) { return toDec(state[key]) }

private String snowUnit() { return unitSystemIsMetric() ? "mm" : "in" }

private BigDecimal mmToSnowUnits(BigDecimal mm) { return unitSystemIsMetric() ? mm : convert_mm_to_in(mm) }

private BigDecimal distanceToMm(BigDecimal val) {
  switch (settings.distanceUnit?.toString()) {
  case "mm": return val
  case "cm": return val * 10
  default:   return convert_in_to_mm(val)       // inches
  }
}

private void sendSnow(String attrib, BigDecimal value) {
  BigDecimal v = value.toFloat().round(1).toBigDecimal()
  sendEvent([name: attrib, value: v, unit: snowUnit(), isStateChange: true])
}

private void sendSnowIfChanged(String attrib, BigDecimal value) {
  BigDecimal rounded = value.toFloat().round(1).toBigDecimal()
  BigDecimal current = device.currentValue(attrib) as BigDecimal
  if (current == null || current.compareTo(rounded) != 0) sendSnow(attrib, rounded)
}

private void sendRate(BigDecimal value) {
  sendEvent([name: "snowRate", value: value, unit: snowUnit() + "/h", isStateChange: true])
}

private Map emptyDays()   { return (1..31).collectEntries { [(it.toString()): 0.0] } }
private Map emptyMonths() { return (1..12).collectEntries { [(it.toString()): 0.0] } }

private void resetAccumulators() {
  state.globalDays = emptyDays()
  state.globalMonths = emptyMonths()
  state.currentWeekDepth = 0.0
  state.currentMonthDepth = 0.0
  state.currentYearDepth = 0.0
  state.lastMonthDepth = 0.0
}

private BigDecimal depthThresholdMm() {
  return (settings.depthSensorSensitivity != null) ? settings.depthSensorSensitivity.toString().toBigDecimal() : 5.0
}

// Distance input -------------------------------------------------------------------------------------------------------------

void setDistance(distanceIn) {
  //
  // Command input: distance from the sensor to the snow surface (in the unit selected in the preferences).
  // Reported as airDistance, then all the snow attributes are updated from it.
  //
  try {
    BigDecimal distance = null
    try { distance = (distanceIn == null) ? null : distanceIn.toString().trim().toBigDecimal() } catch (Exception ignored) { distance = null }

    if (distance == null || distance < 0) {
      logError("setDistance: invalid distance '${distanceIn}'")
      return
    }

    BigDecimal mm = distanceToMm(distance)

    // airDistance in display units
    BigDecimal shown = mmToSnowUnits(mm)
    BigDecimal rounded = shown.toFloat().round(unitSystemIsMetric() ? 1 : 2).toBigDecimal()
    BigDecimal current = device.currentValue("airDistance") as BigDecimal
    if (current == null || current.compareTo(rounded) != 0) sendEvent([name: "airDistance", value: rounded, unit: snowUnit()])

    sendEvent([name: "lastUpdate", value: new Date().format('MM/dd/yyyy h:mm a', location.timeZone)])

    state.lastReadingT = now()

    snowLog("setDistance ${distance} ${settings.distanceUnit ?: 'in'} = ${mm} mm")

    // surface level = -(distance): only differences between levels are ever used
    updateSnowLive(mm.negate())
  }
  catch (Exception e) {
    logError("Exception in setDistance(): ${e}")
  }
}

// Snow calculations ----------------------------------------------------------------------------------------------------------

private void updateSnowLive(BigDecimal nowMm) {
  //
  // Called on every distance reading - updates ALL the snow attributes live:
  //   snowHourly  = confirmed level now - confirmed level at the top of the hour. Signed: this is the ONLY value that goes
  //                 negative (melt/settling) and it is never applied to any total.
  //   snowDaily   = snow that FELL today (gain only, never negative, never reduced)
  //   snowWeekly / snowMonthly / snowYearly = snow that fell in the completed days + today's gain so far (never reduced)
  //
  // Everything works on a "confirmed level" (the reference). A change of the reading from the reference of more than the
  // sensitivity (in either direction) is only accepted when TWO CONSECUTIVE readings both moved the same way:
  //   - 1st reading moved: remembered as pending, nothing changes
  //   - 2nd reading moved the same way: confirmed - the reference moves to the one of the two readings closer to the old
  //     reference (the more conservative). A rise is added to today's gain, a drop (melt/settling) changes no total.
  //   - a reading that moves the other way, or comes back within the sensitivity, cancels the pending change.
  // So up/down/up (sensor bounce) never registers anything.
  //
  state.latestDepthMm = nowMm

  // confirmed reference level
  BigDecimal ref = stateDecimal("dayRefDepth")
  if (ref == null) {
    snowLog("no reference level yet, using ${nowMm} mm")
    state.dayRefDepth = nowMm
    ref = nowMm
  }

  BigDecimal hourBase = stateDecimal("hourStartDepth")
  if (hourBase == null) { state.hourStartDepth = ref; hourBase = ref }

  BigDecimal dayGain = stateDecimal("dayGain") ?: 0.0
  BigDecimal diffMm = nowMm - ref
  BigDecimal threshold = depthThresholdMm()

  String dir = null
  if (diffMm >= threshold) dir = "up"
  else if (diffMm <= -threshold) dir = "down"

  if (dir == "up") state.lastRiseT = now()

  if (dir == null) {
    // within the sensitivity of the reference: any pending change was noise
    if (state.pendingDir != null) snowLog("back within ${threshold} mm of the reference ${ref} mm: pending ${state.pendingDir} change cancelled")
    state.remove("pendingDir")
    state.remove("pendingMm")
  }
  else if (state.pendingDir == dir) {
    // second consecutive reading in the same direction: confirmed
    BigDecimal pendingMm = stateDecimal("pendingMm")
    BigDecimal level = (dir == "up") ? nowMm.min(pendingMm) : nowMm.max(pendingMm)
    BigDecimal change = level - ref

    state.remove("pendingDir")
    state.remove("pendingMm")
    state.dayRefDepth = level
    ref = level

    if (dir == "up") {
      dayGain += mmToSnowUnits(change)
      state.dayGain = dayGain
      recordGainForRate(change)
      snowLog("rise confirmed ${change} mm (readings ${pendingMm} and ${nowMm}): gain, today so far ${dayGain}")
    }
    else {
      snowLog("drop confirmed ${change} mm (readings ${pendingMm} and ${nowMm}): melt/settling - reference lowered, no total changed")
    }
  }
  else {
    // first reading beyond the sensitivity (or one that moved the opposite way): wait for a second one
    state.pendingDir = dir
    state.pendingMm = nowMm
    snowLog("level ${dir == 'up' ? 'rose' : 'fell'} ${diffMm} mm (${ref} -> ${nowMm}): waiting for a second reading in the same direction")
  }

  // hourly: net change of the confirmed level since the top of the hour (signed, display only)
  sendSnowIfChanged("snowHourly", mmToSnowUnits(ref - hourBase))

  // a change waiting for its second reading needs the poll too, in case the sensor stays quiet
  if (state.pendingDir != null) runIn(60, "pollSnow")

  sendSnowIfChanged("snowDaily", dayGain)
  sendSnowIfChanged("snowWeekly", (stateDecimal("currentWeekDepth") ?: 0.0) + dayGain)
  sendSnowIfChanged("snowMonthly", (stateDecimal("currentMonthDepth") ?: 0.0) + dayGain)
  sendSnowIfChanged("snowYearly", (stateDecimal("currentYearDepth") ?: 0.0) + dayGain)

  updateSnowRate()
}

// ------------------------------------------------------------

private Integer snowRateWindowMinutes() {
  Integer w = (settings.snowRateWindow != null) ? settings.snowRateWindow.toString().toBigDecimal().intValue() : 30
  if (w < 5) w = 5
  if (w > 60) w = 60
  return (w)
}

private void recordGainForRate(BigDecimal gainMm) {
  //
  // Remember each confirmed rise (with its time) so the rate can be worked out over a rolling window
  //
  List entries = (state.gainLog ?: []) as List
  entries.add([t: now(), mm: gainMm.toString()])
  state.gainLog = entries
}

private Integer snowStopMinutes() {
  Integer m = (settings.snowStopMinutes != null) ? settings.snowStopMinutes.toString().toBigDecimal().intValue() : 3
  if (m < 1) m = 1
  if (m > 30) m = 30
  return (m)
}

private void updateSnowRate() {
  //
  // Recalculated on every distance reading AND by the once-a-minute poll (pollSnow) while it is snowing, because the sensor
  // only reports when the distance changes.
  //
  //   snowRate = snow that fell in the last N minutes (the rate window), scaled to one hour: in/h (mm/h if metric).
  //   Only gains count, so it never goes negative.
  //
  //   Snow stopped: when no rise has been seen for "snowStopMinutes" (default 3) the snow rate is simply set to 0, the
  //   recorded rises are forgotten and the polling stops. A new rise starts the rate (and the polling) again.
  //
  Integer window = snowRateWindowMinutes()
  Long nowT = now()
  Long cutoff = nowT - (window * 60000L)

  List entries = ((state.gainLog ?: []) as List).findAll { (it.t as Long) >= cutoff }

  BigDecimal windowMm = 0.0
  entries.each { windowMm += toDec(it.mm) }

  BigDecimal perHour = mmToSnowUnits(windowMm) * (60.0 / window)
  BigDecimal rounded = perHour.toFloat().round(2).toBigDecimal()

  Long lastRise = (state.lastRiseT ?: 0) as Long
  Long quietMs = snowStopMinutes() * 60000L

  if (rounded > 0 && (nowT - lastRise) >= (quietMs - 5000L)) {
    snowLog("rate: no new snow for ${snowStopMinutes()} min - snow has stopped, rate set to 0")
    entries = []
    rounded = 0.0
  }

  state.gainLog = entries

  snowLog("rate: ${entries.size()} rise(s) in the last ${window} min = ${windowMm} mm -> ${rounded} ${snowUnit()}/h")

  BigDecimal current = device.currentValue("snowRate") as BigDecimal
  if (current == null || current.compareTo(rounded) != 0) sendRate(rounded)

  // keep polling every minute while it is snowing; the poll stops by itself once the rate is 0
  if (rounded > 0) runIn(60, "pollSnow")
}

void pollSnow() {
  //
  // Once-a-minute poll, running while it is snowing (rate above zero) and while a change is waiting for confirmation.
  // The sensor only reports when the distance changes, so when the snow stops nothing else would call us: the poll is what
  // notices that nothing has changed and sets the rate to 0.
  //   - If no reading arrived in the last minute and the last one is recent, the unchanged distance is applied again as
  //     a reading: that confirms a pending change and recalculates everything.
  //   - Otherwise only the rate is recalculated (it decays with time).
  //
  try {
    Long last = (state.lastReadingT ?: 0) as Long
    Long age = now() - last
    BigDecimal latest = stateDecimal("latestDepthMm")

    if (latest != null && age >= 55000L && age <= 600000L) {
      snowLog("poll: no new reading for ${(age / 1000).toInteger()} s, distance unchanged - applying it again")
      updateSnowLive(latest)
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

// Scheduling -----------------------------------------------------------------------------------------------------------------

private void scheduleDepthJobs() {
  unscheduleDepthJobs()

  String dow = (settings.weekStartDay ?: "SUN").toString()

  schedule("0 0 * ? * * *", "storeHourlyDepth")                       // top of every hour: start a new hour
  schedule("55 59 23 ? * * *", "storeDailyDepth")                     // every day at 23:59:55
  schedule("0 1 0 ? * ${dow} *".toString(), "storeWeeklyDepth")       // first day of the week at 00:01
  schedule("0 2 0 1 * ? *", "storeMonthlyDepth")                      // 1st of the month at 00:02
  snowLog("depth jobs scheduled (week starts ${dow})")
}

private void unscheduleDepthJobs() {
  unschedule("storeHourlyDepth")
  unschedule("storeDailyDepth")
  unschedule("storeWeeklyDepth")
  unschedule("storeMonthlyDepth")
}

private void initDepthRecording(Boolean force) {
  if (force || state.globalsInitialized != true) {
    logInfo("Initializing snow depth recording (force = ${force})")

    resetAccumulators()
    state.remove("dayRefDepth")
    state.remove("pendingDir")
    state.remove("pendingMm")
    state.remove("gainLog")
    state.remove("lastRiseT")
    state.remove("dayGain")
    state.remove("hourStartDepth")
    state.remove("latestDepthMm")

    sendSnow("snowHourly", 0.0)
    sendRate(0.0)
    sendSnow("snowDaily", 0.0)
    sendSnow("snowWeekly", 0.0)
    sendSnow("snowMonthly", 0.0)
    sendSnow("snowYearly", 0.0)

    state.globalsInitialized = true
  }

  // always (re)schedule in case the jobs were lost
  scheduleDepthJobs()
}

// Period jobs ----------------------------------------------------------------------------------------------------------------

void storeHourlyDepth() {
  //
  // Top of the hour: start a new hour from the current confirmed level
  //
  logInfo("In store hourly depth - starting a new hour")

  BigDecimal level = stateDecimal("dayRefDepth") ?: stateDecimal("latestDepthMm")
  if (level == null) {
    log.warn "Hourly snow: no distance received yet"
    return
  }

  state.hourStartDepth = level
  sendSnow("snowHourly", 0.0)
}

// ------------------------------------------------------------

void storeDailyDepth() {
  //
  // End of the day: lock in today's gain (the live values already show it), then start a new day with 0 gain
  //
  logInfo("In store daily depth")

  BigDecimal gain = stateDecimal("dayGain") ?: 0.0

  // today's slot (an extra manual run on the same day adds to it)
  String day = new Date().format("dd", location.timeZone).toInteger().toString()
  Map days = state.globalDays ?: emptyDays()
  days[day] = (toDec(days[day]) ?: 0.0) + gain
  state.globalDays = days

  state.currentWeekDepth = (stateDecimal("currentWeekDepth") ?: 0.0) + gain
  state.currentMonthDepth = (stateDecimal("currentMonthDepth") ?: 0.0) + gain
  state.currentYearDepth = (stateDecimal("currentYearDepth") ?: 0.0) + gain

  snowLog("day ${day}: gained ${gain}; week ${state.currentWeekDepth}, month ${state.currentMonthDepth}, year ${state.currentYearDepth}")

  // new day: the weekly/monthly/yearly values stay the same (they now include today), daily starts again from 0.
  // The moving reference level is kept as is.
  state.dayGain = 0.0
  sendSnow("snowDaily", 0.0)
  sendEvent([name: 'monthDepthStats', value: state.globalDays.toString(), isStateChange: true])
}

// ------------------------------------------------------------

void storeWeeklyDepth() {
  logInfo("In store weekly depth - starting a new week")
  state.currentWeekDepth = 0.0
  sendSnow("snowWeekly", 0.0)
}

// ------------------------------------------------------------

void storeMonthlyDepth() {
  //
  // Runs on the 1st of the month: roll the month that just ended into snowLastMonth
  //
  logInfo("In store Monthly depth")

  Date nowDate = new Date()
  Integer thisMonth = nowDate.format("M", location.timeZone).toInteger()
  Integer thisYear = nowDate.format("yyyy", location.timeZone).toInteger()

  Integer lastMonth = (thisMonth == 1) ? 12 : thisMonth - 1
  Integer lastMonthYear = (thisMonth == 1) ? thisYear - 1 : thisYear
  Integer mdays = LocalDate.of(lastMonthYear, lastMonth, 1).lengthOfMonth()
  snowLog("last month: ${lastMonth}/${lastMonthYear}, ${mdays} days")

  Map days = state.globalDays ?: emptyDays()
  BigDecimal total = 0.0
  for (Integer d = 1; d <= mdays; d++) total += (toDec(days[d.toString()]) ?: 0.0)

  total = total.toFloat().round(1).toBigDecimal()

  Map months = state.globalMonths ?: emptyMonths()
  months[lastMonth.toString()] = total
  state.globalMonths = months
  state.lastMonthDepth = total

  logInfo("month total: ${total}, days: ${mdays}, global month stats: ${months}")

  sendSnow("snowLastMonth", total)
  sendEvent([name: 'yearDepthStats', value: months.toString(), isStateChange: true])

  // start the new month
  state.globalDays = emptyDays()
  state.currentMonthDepth = 0.0
  sendSnow("snowMonthly", 0.0)
  sendEvent([name: 'monthDepthStats', value: state.globalDays.toString(), isStateChange: true])
}

// ------------------------------------------------------------

void storeYearlyDepth() {
  //
  // Manual: run at the end of the snow season. Saves the running total as last year's and starts over.
  //
  logInfo("In store Yearly Stats")

  BigDecimal yearTotal = (stateDecimal("currentYearDepth") ?: 0.0) + (stateDecimal("dayGain") ?: 0.0)
  sendSnow("snowLastYear", yearTotal)

  resetSnowTotals()
}

// Commands -------------------------------------------------------------------------------------------------------------------

void resetSnowTotals() {
  //
  // Zero hourly/daily/weekly/monthly/yearly totals, the rate and the day/month tables. The reference levels are deliberately
  // NOT cleared, otherwise the whole snowpack would be counted as new snow on the next reading. snowLastYear is left alone.
  //
  logInfo("Resetting snow totals! (Leaves last year's total alone)")

  resetAccumulators()

  state.dayGain = 0.0
  state.remove("pendingDir")
  state.remove("pendingMm")
  state.remove("gainLog")
  state.remove("lastRiseT")
  if (stateDecimal("latestDepthMm") != null) {
    state.dayRefDepth = stateDecimal("latestDepthMm")
    state.hourStartDepth = stateDecimal("latestDepthMm")
  }

  unschedule("pollSnow")
  sendRate(0.0)
  sendSnow("snowHourly", 0.0)
  sendSnow("snowDaily", 0.0)
  sendSnow("snowWeekly", 0.0)
  sendSnow("snowMonthly", 0.0)
  sendSnow("snowYearly", 0.0)
  sendSnow("snowLastMonth", 0.0)
  sendEvent([name: 'yearDepthStats', value: state.globalMonths.toString(), isStateChange: true])
  sendEvent([name: 'monthDepthStats', value: state.globalDays.toString(), isStateChange: true])
}

void snowStatus() {
  //
  // Logs everything needed to see the state of the measurement. Always logs, regardless of the debug switch.
  //
  log.warn "---- Snow Depth Measurement status ----"
  log.info "distance unit: ${settings.distanceUnit} | system: ${unitSystemIsMetric() ? 'metric' : 'imperial'} | sensitivity: ${settings.depthSensorSensitivity} mm | rate window: ${settings.snowRateWindow} min | stop after: ${settings.snowStopMinutes ?: 3} min | last reading: ${state.lastReadingT ? ((now() - (state.lastReadingT as Long)) / 1000).toInteger() + ' s ago' : 'never'} | week starts: ${settings.weekStartDay}"
  log.info "air distance: ${device.currentValue('airDistance')} | last distance received: ${device.currentValue('lastUpdate')}"
  log.info "latest surface level (-distance) ${state.latestDepthMm} mm | reference ${state.dayRefDepth} mm | hour start ${state.hourStartDepth} mm | pending ${state.pendingDir ?: 'none'} ${state.pendingMm ?: ''}"
  log.info "today's gain ${state.dayGain} | completed days: week ${state.currentWeekDepth}, month ${state.currentMonthDepth}, year ${state.currentYearDepth}"
  log.info "attributes: hourly ${device.currentValue('snowHourly')} | rate ${device.currentValue('snowRate')} | daily ${device.currentValue('snowDaily')} | weekly ${device.currentValue('snowWeekly')} | monthly ${device.currentValue('snowMonthly')} | yearly ${device.currentValue('snowYearly')}"

  if (state.latestDepthMm == null) log.warn "No distance has been received yet. Send one with the setDistance command."
}

void accumulateAndResetYearlyTotals() { storeYearlyDepth() }

// Driver lifecycle -----------------------------------------------------------------------------------------------------------

void installed() {
  try {
    initDepthRecording(true)
    sendEvent([name: "status", value: "OK"])
  }
  catch (Exception e) {
    logError("Exception in installed(): ${e}")
  }
}

void updated() {
  try {
    if (settings.debug) {
      log.debug "Turning off debug logging in 1/2 hour!"
      runIn(1800, logsOff)
    }

    // keeps accumulated totals, (re)creates the schedules (e.g. after a change of the week start day)
    initDepthRecording(false)

    // resume the poll if the snow rate was still above zero
    if (((device.currentValue("snowRate") as BigDecimal) ?: 0.0) > 0) runIn(60, "pollSnow")
    sendEvent([name: "status", value: "OK"])
  }
  catch (Exception e) {
    logError("Exception in updated(): ${e}")
  }
}

void parse(String msg) {
  // Virtual device: nothing to parse
}

// EOF ------------------------------------------------------------------------------------------------------------------------