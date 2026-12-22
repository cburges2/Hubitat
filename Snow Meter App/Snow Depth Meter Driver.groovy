/**
 * Driver: Snow Depth Meter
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
 * Thin child driver of the "Snow Depth Meter" app. It only displays the attributes the app sends and forwards its
 * commands to the app. All calculations (and the stored totals) live in the app.
 *
 * Correcting totals: each total has its own command (setSnowDaily, setSnowWeekly, ...). The value is in inches
 * (mm if the app is set to metric). Use them at any time, e.g. after the sensor was disturbed or the app was reinstalled.
 */

metadata {
  definition(name: "Snow Depth Meter", namespace: "Hubitat", author: "Claude AI") {
    capability "Sensor"

    attribute "airDistance", "number"
    attribute "snowRate", "number"
    attribute "snowHourly", "number"
    attribute "snowDaily", "number"
    attribute "snowWeekly", "number"
    attribute "snowMonthly", "number"
    attribute "snowYearly", "number"
    attribute "snowLastMonth", "number"
    attribute "snowLastYear", "number"
    attribute "monthDepthStats", "string"
    attribute "yearDepthStats", "string"
    attribute "lastUpdate", "string"
    attribute "status", "string"

    command "setSnowDaily", [[name: "Inches (mm if metric)*", type: "NUMBER", description: "Set today's snow total"]]
    command "setSnowWeekly", [[name: "Inches (mm if metric)*", type: "NUMBER", description: "Set this week's snow total"]]
    command "setSnowMonthly", [[name: "Inches (mm if metric)*", type: "NUMBER", description: "Set this month's snow total"]]
    command "setSnowYearly", [[name: "Inches (mm if metric)*", type: "NUMBER", description: "Set this season's snow total"]]
    command "setSnowLastMonth", [[name: "Inches (mm if metric)*", type: "NUMBER", description: "Set last month's snow total"]]
    command "setSnowLastYear", [[name: "Inches (mm if metric)*", type: "NUMBER", description: "Set last season's snow total"]]
    command "setDistance", [[name: "Distance*", type: "NUMBER", description: "Inches (mm if metric) from the sensor to the snow surface, for testing"]]
    command "resetSnowTotals"
    command "accumulateAndResetYearlyTotals"
    command "snowStatus"
  }
}

// Called by the app to push events ---------------------------------------------------------------------------------------------

void setValues(List events) {
  events.each { sendEvent(it) }
}

// Commands (forwarded to the app) ----------------------------------------------------------------------------------------------

private void setTotal(String attribute, Object value) {
  if (value == null) {
    log.error "Snow Depth Meter: a value is required"
    return
  }
  parent?.setTotal(attribute, value.toString().toBigDecimal())
}

void setSnowDaily(value)     { setTotal("snowDaily", value) }
void setSnowWeekly(value)    { setTotal("snowWeekly", value) }
void setSnowMonthly(value)   { setTotal("snowMonthly", value) }
void setSnowYearly(value)    { setTotal("snowYearly", value) }
void setSnowLastMonth(value) { setTotal("snowLastMonth", value) }
void setSnowLastYear(value)  { setTotal("snowLastYear", value) }

void setDistance(value) {
  if (value == null) {
    log.error "Snow Depth Meter: a distance is required"
    return
  }
  parent?.manualDistance(value.toString().toBigDecimal())
}

void resetSnowTotals()               { parent?.resetSnowTotals() }
void accumulateAndResetYearlyTotals() { parent?.startNewSeason() }
void snowStatus()                    { parent?.logStatus() }

// EOF --------------------------------------------------------------------------------------------------------------------------