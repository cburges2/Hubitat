metadata {
    definition(
        name: "Button Switch Parent",
        namespace: "custom",
        author: "Your Name",
        description: "Parent device for Button Switch Link child switches"
    ) {
        capability "Refresh"
    }
}

def installed() {
    state.switches = state.switches ?: []
    state.offSeq = state.offSeq ?: [:]
}

def updated() {
    installed()
}

def refresh() {
    getChildDevices().each { child ->
        child.refresh()
    }
}

def uninstalled() {
    getChildDevices().each { child ->
        try {
            deleteChildDevice(child.deviceNetworkId)
        } catch (e) {
            log.warn "uninstalled: could not delete ${child.deviceNetworkId}: ${e.message}"
        }
    }
}

def syncConfig(String groupId, Integer offDelay, List switches) {
    state.groupId = groupId
    state.offDelay = offDelay ?: 500
    state.switches = switches ?: []
    reconcileChildren()
}

private void reconcileChildren() {
    def existing = getChildDevices()
    def desired = state.switches.collect { it.childDni }

    existing.each { child ->
        if (!(child.deviceNetworkId in desired)) {
            deleteChildDevice(child.deviceNetworkId)
        }
    }

    // The parent device's visible name. Falls back gracefully.
    def parentName = device.displayName ?: device.name ?: "Button Switch Parent"

    state.switches.each { sw ->
        def child = getChildDevice(sw.childDni)

        if (!child) {
            try {
                child = addChildDevice(
                    "hubitat",
                    "Generic Component Switch",
                    sw.childDni,
                    [
                        name: parentName,
                        label: sw.label,
                        isComponent: true
                    ]
                )
                child.sendEvent(name: "switch", value: "off", isStateChange: true)
            } catch (e) {
                log.error "Could not create child ${sw.childDni}: ${e.message}"
            }
        } else {
            child.setLabel(sw.label)

            // Try to update the name for already-existing children.
            // If setName is not available, the child keeps its old name;
            // deleting and re-adding the switch will recreate it with the
            // correct name.
            try {
                if (child.name != parentName) {
                    child.setName(parentName)
                }
            } catch (e) {
                log.warn "Could not update name for ${child.deviceNetworkId}: ${e.message}"
            }
        }
    }
}

def componentOn(child) {
    state.offSeq = state.offSeq ?: [:]

    def sw = state.switches?.find { it.childDni == child.deviceNetworkId }
    if (!sw) {
        log.warn "componentOn: no switch config for ${child.deviceNetworkId}"
        child.sendEvent(name: "switch", value: "off", isStateChange: true)
        return
    }

    try {
        parent.sendButtonCommand(state.groupId, sw.action, sw.buttonNumber as Integer)
    } catch (e) {
        log.error "componentOn: could not send button command: ${e.message}"
    }

    child.sendEvent(name: "switch", value: "on", isStateChange: true)

    def dni = child.deviceNetworkId
    def seq = (state.offSeq[dni] ?: 0) + 1
    state.offSeq[dni] = seq

    def delay = Math.max(0, (state.offDelay ?: 500) as Integer)
    runInMillis(delay, "finishSwitchOff", [data: [dni: dni, seq: seq]])
}

def componentOff(child) {
    state.offSeq = state.offSeq ?: [:]
    def dni = child.deviceNetworkId
    state.offSeq[dni] = (state.offSeq[dni] ?: 0) + 1
    child.sendEvent(name: "switch", value: "off", isStateChange: true)
}

def componentRefresh(child) {
    def current = child.currentValue("switch") ?: "off"
    child.sendEvent(name: "switch", value: current, isStateChange: true)
}

def finishSwitchOff(data) {
    def dni = data?.dni
    if (!dni) return

    def child = getChildDevice(dni)
    if (!child) return

    if ((state.offSeq[dni] ?: 0) != data.seq) return

    child.sendEvent(name: "switch", value: "off", isStateChange: true)
}