/**
 *  Roborock Scheduler Display Tile (Child Device Component)
 *
 *  v. 3.2  - 12/26/26 - Added vacKey attribute (cancel / empty bin / wash mop button codes per robot)
 *  v. 3.1  - 12/12/26 - History text pinned top-left; output limited to the 1024-character attribute limit
 *  v. 3.0  - 11/15/26 - Use settings.historySize; replace() instead of regex replaceAll();
 *                       setAppFrame only sends an event when the HTML changed; history timestamps use hub time zone
 *  v. 2.41 - 11/08/26 - Added historyList attribute + addHistoryEvent command + historySize preference
 */
metadata {
    definition (name: "Roborock Scheduler Display Tile", namespace: "Hubitat", author: "Chris Burgess") {
        capability "PushableButton"
        capability "Actuator"

        attribute "schedulerStatus", "string"
        attribute "roomKey", "string"
        attribute "vacKey", "string"
        attribute "sequenceListVac1", "string"
        attribute "sequenceListVac2", "string"
        attribute "sequenceListVac3", "string"
        attribute "sequenceListVac4", "string"
        attribute "sequenceListVac5", "string"
        attribute "dashboardSettings", "string"
        attribute "historyList", "string"

        attribute "binPercent1", "string"
        attribute "binPercent2", "string"
        attribute "binPercent3", "string"
        attribute "binPercent4", "string"
        attribute "binPercent5", "string"
        attribute "binPercent6", "string"
        attribute "binPercent7", "string"
        attribute "binPercent8", "string"
        attribute "binPercent9", "string"
        attribute "binPercent10", "string"
    }
}

preferences {
    input (name: "historySize", type: "number",
           title: "History events to display (5-20)",
           defaultValue: 10, range: "5..20", required: true)
}

def installed() {
    log.info "Roborock Display Tile Component initialized."
    sendEvent(name: "numberOfButtons", value: 1000)
    setAppFrame()
    if (state.historyList == null) state.historyList = []
    sendEvent(name: "historyList", value: renderHistoryHtml(state.historyList as List))
}

def updated() {
    setAppFrame()
    // Re-trim history in case the size preference shrank
    List current = (state.historyList ?: []) as List
    List trimmed = current.take(getHistoryMaxSize())
    state.historyList = trimmed
    sendEvent(name: "historyList", value: renderHistoryHtml(trimmed))
}

def push(buttonNumber) {
    Integer btnNum = 0
    try {
        btnNum = buttonNumber != null ? buttonNumber.toString().toInteger() : 0
    } catch (Exception e) {
        log.warn "Invalid button number received: ${buttonNumber}"
        return
    }

    sendEvent(name: "pushed", value: btnNum, isStateChange: true)

    if (parent) {
        parent.childDeviceButtonHandler(btnNum)
    } else {
        log.error "No parent app found for Roborock Scheduler Display Tile"
    }
}

def setNumberOfButtons(Integer num) {
    if (num != null && num > 0) {
        sendEvent(name: "numberOfButtons", value: num)
    }
}

// ---------------------------------------------------------------------------
// History Management
// ---------------------------------------------------------------------------

def addHistoryEvent(String roomName, String status) {
    if (!roomName) return
    if (!status) return
    String s = status.toString().trim().toLowerCase()
    if (!(s in ["started", "completed", "canceled"])) {
        log.warn "addHistoryEvent: ignoring unsupported status '${status}'"
        return
    }

    int maxSize = getHistoryMaxSize()
    String timestamp = new Date().format("MMM d, h:mm a", location.timeZone)
    String entry = "${timestamp} - ${roomName} ${s}"

    List newList = [entry] + ((state.historyList ?: []) as List)
    if (newList.size() > maxSize) {
        newList = newList.take(maxSize)
    }
    state.historyList = newList

    sendEvent(name: "historyList", value: renderHistoryHtml(newList))
}

def clearHistory() {
    state.historyList = []
    sendEvent(name: "historyList", value: renderHistoryHtml([]))
}

int getHistoryMaxSize() {
    int size = 10
    try {
        if (settings.historySize != null) {
            size = settings.historySize.toString().toInteger()
        }
    } catch (Exception e) {
        size = 10
    }
    if (size < 5) size = 5
    if (size > 20) size = 20
    return size
}

String renderHistoryHtml(List entries) {
    // Styles in the text override the dashboard's centering: full width + left-aligned, and pushed to the top
    // (height:100% / margin-bottom:auto / align-self:flex-start). No positioning, so the device page is unaffected.
    String open = "<div style='width:100%;height:100%;box-sizing:border-box;margin-bottom:auto;align-self:flex-start;padding:4px 22px 4px 8px;text-align:left;font:12px/1.6 sans-serif'>"
    String close = "</div>"
    if (!entries || entries.size() == 0) {
        return open + "<span style='color:#888'>No history yet.</span>" + close
    }

    // Attributes are limited to 1024 characters: show as many of the newest entries as fit
    int budget = 1024 - open.length() - close.length()
    StringBuilder sb = new StringBuilder()
    for (int idx = 0; idx < entries.size(); idx++) {
        // plain replace(): no regex compile on every call
        String entryText = (entries[idx]?.toString() ?: '').replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;')
        int add = entryText.length() + (idx > 0 ? 4 : 0)
        if (sb.length() + add > budget) {
            log.debug "History display limited to ${idx} of ${entries.size()} entries (1024-character attribute limit)"
            break
        }
        if (idx > 0) sb.append("<br>")
        sb.append(entryText)
    }
    return open + sb.toString() + close
}

// ---------------------------------------------------------------------------
// App Settings Frame
// ---------------------------------------------------------------------------

def setAppFrame() {
    def hub = location.hubs[0]
    def hubIP = hub?.getDataValue("localIP")
    def appId = device.getParentAppId() ?: parent?.id
    if (hubIP && appId) {
        def url = "http://${hubIP}/installedapp/configure/${appId}/mainPage"
        String html = getAppButton(url)
        // Skip the event if the dashboard attribute already holds this exact HTML
        if (device.currentValue("dashboardSettings") != html) {
            sendEvent(name: "dashboardSettings", value: html)
        }
    }
}

def getAppButton(url) {
    def mId = "m${device.id}"
    def fId = "f${device.id}"
    
    String s1 = "height:100%;width:100%;background:#e0e0e0;border:2px solid #999;border-radius:4px;color:#333;font-weight:bold;font-size:16px;cursor:pointer;"
    String s2 = "display:none;position:fixed;top:5%;left:5%;width:90%;height:90%;background:rgba(0,0,0,0.8);z-index:99;"
    String s3 = "position:absolute;top:5px;right:5px;font-size:16px;color:#fff;background:#000;border:1px solid #fff;cursor:pointer;padding:2px 6px;z-index:100;"
    
    return "<button style='${s1}' onclick='document.getElementById(\"${mId}\").style.display=\"block\";document.getElementById(\"${fId}\").src=\"${url}\";'>Settings</button>" +
           "<div id='${mId}' style='${s2}'>" +
           "<button style='${s3}' onclick='document.getElementById(\"${mId}\").style.display=\"none\";'>X</button>" +
           "<iframe id='${fId}' style='width:100%;height:100%;border:none;'></iframe>" +
           "</div>"
}