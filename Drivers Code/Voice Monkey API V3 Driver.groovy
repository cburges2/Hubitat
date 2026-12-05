/**
 *  Voice Monkey API Hubitat Parent Driver
 *  v3 Endpoints: /devices, /announce, /trigger, /flow
 */
import groovy.json.JsonSlurper

metadata {
    definition (name: "Voice Monkey V3 API Driver", namespace: "custom", author: "AI Assistant") {
        capability "Actuator"
        capability "Notification"

        command "deviceNotification", ["String"]
        command "sendAnnouncement", [
            [name:"Device*", type: "STRING", description: "Speaker ID"],
            [name:"Speech*", type: "STRING", description: "Text to announce"],
            [name:"Media URL", type: "STRING", description: "Audio file URL (Optional)"],
            [name:"Voice", type: "STRING", description: "Voice override (Optional)"]
        ]
        command "triggerRoutine", [[name:"Device*", type: "STRING", description: "Routine Trigger ID"]]
        command "executeFlow", [
            [name:"Flow ID*", type: "STRING", description: "Flow Request Reference (e.g. 1234)"],
            [name:"Target Device", type: "STRING", description: "Device path override (Optional)"]
        ]
        command "setVariable", [
            [name:"Variable Name*", type: "STRING", description: "Variable Name"],
            [name:"Variable Value*", type: "STRING", description: "Variable Value"]
        ]
        command "discoverAll"
        attribute "lastUpdatedVariable", "string"
    }
    preferences {
        input "apiToken", "text", title: "API Token", description: "Voice Monkey v3 Token", required: true
        input "defaultDevice", "text", title: "Default Device ID", required: false
        input "logEnable", "bool", title: "Enable logging", defaultValue: true
    }
}

def installed() { log.info "Voice Monkey Driver Installed" }
def updated() { initialize() }
def initialize() { discoverAll() }
def discoverAll() { discoverAssets() }

def discoverAssets() {
    if (!apiToken) { log.error "API Token missing."; return }
    try {
        asynchttpGet("handleDiscoveryResponse", [
            uri: "https://api-v3.voicemonkey.io/devices",
            headers: ["Authorization": "Bearer ${apiToken.trim()}", "Accept": "application/json"],
            timeout: 10
        ])
    } catch (e) { log.error "discoverAssets initialization failed: ${e.message}" }
}

def handleDiscoveryResponse(response, data) {
    try {
        def rawText = response.data ?: ""
        if (!rawText || rawText.toString().startsWith("<")) {
            log.error "Voice Monkey discovery handshake rejected. Server Status: ${response.getStatus()}"
            return
        }

        def jsonMap = new JsonSlurper().parseText(rawText.toString())
        if (jsonMap && jsonMap.data) {
            jsonMap.data.each { d ->
                if (d.capability == "speakers") {
                    def dni = "${device.id}-monkey-${d.id}"
                    def child = childDevices.find { it.deviceNetworkId == dni }
                    if (!child) {
                        log.info "Adding speaker child: ${d.name}"
                        child = addChildDevice("custom", "Voice Monkey Speaker Device", dni, [completedSetup: true, label: "${device.displayName} - ${d.name}", isComponent: false])
                    }
                    if (child) { child.updateDataValue("monkeyDeviceId", d.id) }
                } else if (d.capability == "routines") {
                    def dni = "${device.id}-routine-${d.id}"
                    def child = childDevices.find { it.deviceNetworkId == dni }
                    if (!child) {
                        log.info "Adding routine child: ${d.name}"
                        child = addChildDevice("custom", "Voice Monkey Routine Button", dni, [completedSetup: true, label: "${device.displayName} - Routine: ${d.name}", isComponent: false])
                    }
                    if (child) { child.updateDataValue("monkeyRoutineId", d.id) }
                }
            }
        }
    } catch (e) { log.error "handleDiscoveryResponse runtime parsing failed: ${e.message}" }
}

def deviceNotification(String txt) {
    sendAnnouncement(defaultDevice, txt, null, null)
}

def sendAnnouncement(String devId, String txt, String url = null, String vc = null) {
    log.info "PARENT sendAnnouncement executing: devId=${devId}, txt=${txt}"
    def payload = [token: apiToken.trim(), device: devId, speech: txt]
    if (url) payload.mediaUrl = url
    if (vc) payload.voice = vc
    sendApiRequest("announce", payload)
}

def triggerRoutine(String devId) { sendApiRequest("trigger", [token: apiToken.trim(), device: devId]) }

def executeFlow(String flId, String tDev = null) {
    def payload = [token: apiToken.trim(), flow: flId]
    if (tDev) payload.device = tDev
    sendApiRequest("flow", payload)
}

def setVariable(String name, String val) {
    sendEvent(name: name, value: val)
    sendApiRequest("variable", [token: apiToken.trim(), variable: name, value: val])
}

/**
 * Resolves URI parsing syntax errors by enforcing clean endpoint concatenation definitions
 */
def sendApiRequest(String ep, Map payload) {
    try {
        def targetUri = "https://api-v3.voicemonkey.io/" + ep
        def params = [
            uri: targetUri,
            headers: ["Content-Type": "application/json", "Accept": "application/json"],
            body: groovy.json.JsonOutput.toJson(payload),
            timeout: 10
        ]
        asynchttpPost("handleGenericApiResponse", params, [endpoint: ep])
    } catch (e) { log.error "Async API Request failed for /${ep}: ${e.message}" }
}

def handleGenericApiResponse(response, data) {
    if (logEnable) log.info "PARENT execution for /${data?.endpoint} complete. Status: ${response.getStatus()} | Response: ${response.data}"
}

def childSpeak(child, String txt) {
    def id = child.getDataValue("monkeyDeviceId")
    if (id) {
        sendAnnouncement(id, txt, null, null)
    } else {
        log.error "PARENT childSpeak failed: Missing monkeyDeviceId database association!"
    }
}

def childPushRoutine(child) {
    def id = child.getDataValue("monkeyRoutineId")
    if (id) triggerRoutine(id)
}

/**
 * THE SINGLE ADDED METHOD: Finds the child routine button containing "Clear Screen" and pushes it.
 */
def parentFindAndPushClearButton() {
    def targetChildButton = childDevices.find { 
        if (it.getDataValue("monkeyRoutineId") != null) {
            def lookupLabel = (it.label ?: "").toLowerCase()
            def lookupName = (it.name ?: "").toLowerCase()
            def lookupDisplay = (it.displayName ?: "").toLowerCase()
            return (lookupLabel.contains("clear screen") || lookupName.contains("clear screen") || lookupDisplay.contains("clear screen"))
        }
        return false
    }
    
    if (targetChildButton) {
        childPushRoutine(targetChildButton)
    } else {
        if (logEnable) log.warn "PARENT clear loop failed: No routine buttons found containing 'Clear Screen'."
    }
}
