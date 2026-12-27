definition(
    name: "Button Switch Link",
    namespace: "custom",
    author: "Your Name",
    description: "Groups virtual switches under one parent device per button device.",
    category: "Convenience",
    iconUrl: "",
    iconX2Url: "",
    singleThreaded: true,
    installOnOpen: true
)

preferences {
    page(name: "mainPage")
    page(name: "groupPage")
    page(name: "switchPage")
}

// ------------------------------------------------------------
// Lifecycle
// ------------------------------------------------------------

def installed() {
    state.groups = state.groups ?: [:]
    state.nextGroupId = state.nextGroupId ?: 1
    state.nextSwitchId = state.nextSwitchId ?: 1

    state.groups.each { groupId, group ->
        syncParent(groupId)
    }

    log.info "Button Switch Link installed"
}

def updated() {
    installed()
}

def uninstalled() {
    state.groups?.each { groupId, group ->
        def dni = parentDniFor(groupId)
        try {
            deleteChildDevice(dni)
        } catch (e) {
            log.warn "uninstalled: could not delete parent ${dni}: ${e.message}"
        }
    }
}

// ------------------------------------------------------------
// Main page
// ------------------------------------------------------------

def mainPage(params) {
    if (params?.action == "deleteGroup") {
        deleteGroup(params.id)
        state.remove("groupSaveError")
    } else if (params?.action == "cancelGroup") {
        if (state.pendingNewGroupId == params.id) {
            state.remove("pendingNewGroupId")
        }
        state.remove("groupSaveError")
    } else if (params?.action == "saveGroup") {
        if (saveGroup(params.id)) {
            if (state.pendingNewGroupId == params.id) {
                state.remove("pendingNewGroupId")
            }
            state.remove("groupSaveError")
        } else {
            state.groupSaveError = "Could not save. Select a button device first."
        }
    }

    state.groups = state.groups ?: [:]

    def currentDelay = appOffDelay()
    if (state.lastOffDelay == null) {
        state.lastOffDelay = currentDelay
    } else if (state.lastOffDelay != currentDelay) {
        state.lastOffDelay = currentDelay
        resyncAllParents()
    }

    dynamicPage(name: "mainPage", title: "Button Switch Link", install: true, uninstall: true) {
        section("App") {
            label title: "Assign a name", defaultValue: "Button Switch Link"

            input(
                name: "appOffDelay",
                type: "number",
                title: "Turn switches off after (milliseconds)",
                required: true,
                defaultValue: settings.appOffDelay ?: 500,
                submitOnChange: true
            )
        }

        if (state.groupSaveError) {
            section("Error") {
                paragraph "<span style='color:red'>${state.groupSaveError}</span>"
            }
        }

        section("Button devices") {
            def groups = state.groups.values().sort { (it.label ?: "").toLowerCase() }

            if (groups.isEmpty()) {
                paragraph "No button devices configured yet. Select <b>Add a new button device</b> below."
            } else {
                groups.each { group ->
                    def buttonDevice = getButtonDeviceForGroup(group.id)
                    def buttonName = buttonDevice ? buttonDevice.displayName : "Unknown button device"
                    def switchCount = group.switches?.size() ?: 0

                    href(
                        name: "group_${group.id}",
                        page: "groupPage",
                        title: group.label ?: buttonName,
                        description: "${buttonName} • ${switchCount} switch${switchCount == 1 ? '' : 'es'}",
                        params: [id: group.id]
                    )
                }
            }

            href(
                name: "addGroup",
                page: "groupPage",
                title: "Add a new button device",
                description: "Choose a button device and add switches for it",
                params: [id: "new", fresh: "f" + UUID.randomUUID().toString()]
            )
        }
    }
}

// ------------------------------------------------------------
// Group page (button device + switches)
// ------------------------------------------------------------

def groupPage(params) {
    state.groups = state.groups ?: [:]

    if (params?.action == "saveSwitch") {
        if (saveSwitch(params.id, params.switchId)) {
            if (state.pendingNewSwitchId == params.switchId) {
                state.remove("pendingNewSwitchId")
            }
            state.remove("switchSaveError")
        } else {
            state.switchSaveError = "Could not save switch."
        }
    } else if (params?.action == "deleteSwitch") {
        deleteSwitch(params.id, params.switchId)
    } else if (params?.action == "cancelSwitch") {
        if (state.pendingNewSwitchId == params.switchId) {
            state.remove("pendingNewSwitchId")
        }
    } else {
        state.remove("switchSaveError")
    }

    def groupId = params?.id ?: "new"
    boolean isNew = (groupId == "new")

    def fresh = params?.fresh
    if (isNew && fresh && state.lastGroupFreshToken != fresh) {
        state.remove("pendingNewGroupId")
        state.lastGroupFreshToken = fresh
    }

    if (isNew) {
        if (!state.pendingNewGroupId) {
            def n = (state.nextGroupId ?: 1) as Integer
            state.pendingNewGroupId = "g${n}"
            state.nextGroupId = n + 1
        }
        groupId = state.pendingNewGroupId
    }

    // Auto-save the group when a button device is selected, but skip
    // during switch actions so stale state cannot overwrite a just-saved switch.
    boolean isSwitchAction = (params?.action in ["saveSwitch", "deleteSwitch", "cancelSwitch"])
    if (!isSwitchAction) {
        def pendingButton = settings["groupButton_${groupId}"]
        if (pendingButton) {
            autoSaveGroup(groupId, pendingButton)
        }
    }

    def group = state.groups?.get(groupId)
    boolean hasGroup = group != null
    def buttonDevice = getButtonDeviceForGroup(groupId)

    dynamicPage(
        name: "groupPage",
        title: hasGroup ? "Edit button device" : "Add a button device",
        previousPage: "mainPage",
        install: false,
        uninstall: false
    ) {
        section("Button device") {
            input(
                name: "groupButton_${groupId}",
                type: "capability.pushableButton",
                title: "Button device",
                required: false,
                multiple: false,
                defaultValue: buttonDevice ?: "",
                submitOnChange: true
            )

            input(
                name: "groupLabel_${groupId}",
                type: "text",
                title: "Group label (optional)",
                required: false,
                defaultValue: group?.label ?: "",
                submitOnChange: true
            )
        }

        if (buttonDevice) {
            section("Parent device") {
                def groupLabel = (group?.label ?: buttonDevice.displayName).toString().trim()
                paragraph "Parent device: <b>Button Switch Parent - ${groupLabel}</b>"
                paragraph "Child switches will appear indented under this parent in the Devices list."
            }
        }

        if (hasGroup) {
            section("Switches for this button device") {
                if (state.switchSaveError) {
                    paragraph "<span style='color:red'>${state.switchSaveError}</span>"
                }

                def switches = group.switches?.values()?.sort { (it.label ?: "").toLowerCase() } ?: []

                if (switches.isEmpty()) {
                    paragraph "No switches yet. Select <b>Add a new switch</b> below."
                } else {
                    switches.each { sw ->
                        href(
                            name: "switch_${sw.id}",
                            page: "switchPage",
                            title: sw.label ?: "Unnamed switch",
                            description: "${actionLabel(sw.action)} button ${sw.buttonNumber}",
                            params: [id: groupId, switchId: sw.id]
                        )
                    }
                }

                href(
                    name: "addSwitch",
                    page: "switchPage",
                    title: "Add a new switch",
                    description: "Add another switch for ${buttonDevice?.displayName ?: 'this button device'}",
                    params: [id: groupId, switchId: "new"]
                )
            }

            section("Actions") {
                href(
                    name: "saveGroup",
                    page: "mainPage",
                    title: "Save button device settings",
                    description: "Save and return to the main page",
                    params: [action: "saveGroup", id: groupId]
                )

                href(
                    name: "deleteGroup",
                    page: "mainPage",
                    title: "Delete button device",
                    description: "Remove this button device and all its switches",
                    params: [action: "deleteGroup", id: groupId]
                )
            }
        } else {
            section("Actions") {
                href(
                    name: "cancelGroup",
                    page: "mainPage",
                    title: "Cancel button device settings",
                    description: "Discard and return to the main page",
                    params: [action: "cancelGroup", id: groupId]
                )
            }
        }
    }
}

// ------------------------------------------------------------
// Switch page
// ------------------------------------------------------------

def switchPage(params) {
    def groupId = params?.id
    if (!groupId) {
        dynamicPage(name: "switchPage", title: "Error", previousPage: "mainPage") {
            section { paragraph "No group specified." }
        }
        return
    }

    def group = state.groups?.get(groupId)
    if (!group) {
        dynamicPage(name: "switchPage", title: "Error", previousPage: "mainPage") {
            section { paragraph "Group not found." }
        }
        return
    }

    def switchId = params?.switchId ?: "new"
    boolean isNew = (switchId == "new")

    if (isNew) {
        if (!state.pendingNewSwitchId) {
            def n = (state.nextSwitchId ?: 1) as Integer
            state.pendingNewSwitchId = "s${n}"
            state.nextSwitchId = n + 1
        }
        switchId = state.pendingNewSwitchId
    }

    def sw = group.switches?.get(switchId)
    def buttonDevice = getButtonDeviceForGroup(groupId)

    // Respect 0: only fall back to 1 when the stored value is actually null.
    def defaultButtonNumber = (sw?.buttonNumber != null) ? sw.buttonNumber : 1

    dynamicPage(
        name: "switchPage",
        title: isNew ? "Add a switch" : "Edit switch",
        previousPage: "mainPage",
        install: false,
        uninstall: false
    ) {
        section("Button device") {
            paragraph "This switch controls <b>${buttonDevice?.displayName ?: 'Unknown button device'}</b>."
            paragraph "The universal auto-off delay is currently <b>${appOffDelay()} ms</b>."
        }

        section("Switch settings") {
            input(
                name: "switchLabel_${switchId}",
                type: "text",
                title: "Switch label",
                required: true,
                defaultValue: sw?.label ?: "Button Switch",
                submitOnChange: true
            )

            input(
                name: "switchAction_${switchId}",
                type: "enum",
                title: "Action to send when switch turns on",
                options: actionOptions(),
                required: true,
                defaultValue: sw?.action ?: "pushed",
                submitOnChange: true
            )

            input(
                name: "switchNumber_${switchId}",
                type: "number",
                title: "Button number",
                required: true,
                defaultValue: defaultButtonNumber,
                submitOnChange: true
            )
        }

        def selectedAction = (settings["switchAction_${switchId}"] ?: "pushed").toString()
        if (buttonDevice && !supportsAction(buttonDevice, selectedAction)) {
            section("Warning") {
                paragraph "<span style='color:red'>${buttonDevice.displayName} does not advertise support for ${actionLabel(selectedAction)}.</span>"
            }
        }

        section("Actions") {
            href(
                name: "saveSwitch",
                page: "groupPage",
                title: "Save switch settings",
                description: "Apply switch changes and return to the switch list",
                params: [action: "saveSwitch", id: groupId, switchId: switchId]
            )
            href(
                name: "cancelSwitch",
                page: "groupPage",
                title: "Cancel switch settings",
                description: "Discard changes and return to the switch list",
                params: [action: "cancelSwitch", id: groupId, switchId: switchId]
            )
            if (!isNew) {
                href(
                    name: "deleteSwitch",
                    page: "groupPage",
                    title: "Delete switch",
                    description: "Remove this switch from the parent device",
                    params: [action: "deleteSwitch", id: groupId, switchId: switchId]
                )
            }
        }
    }
}

// ------------------------------------------------------------
// Group / switch persistence
// ------------------------------------------------------------

private void autoSaveGroup(String groupId, button) {
    if (!groupId || !button) return

    def label = (settings["groupLabel_${groupId}"] ?: "").toString().trim()
    if (!label) label = button.displayName

    def groups = state.groups ?: [:]
    def group = groups[groupId] ?: [id: groupId, switches: [:]]
    group.label = label
    group.buttonDeviceId = button.id

    groups[groupId] = group
    state.groups = groups

    syncParent(groupId)
}

private boolean saveGroup(String groupId) {
    if (!groupId) return false

    def button = settings["groupButton_${groupId}"]
    if (!button) {
        log.warn "saveGroup: no button device selected for ${groupId}"
        return false
    }

    autoSaveGroup(groupId, button)
    return true
}

private void deleteGroup(String groupId) {
    if (!groupId) return

    def groups = state.groups ?: [:]
    def group = groups.remove(groupId)
    state.groups = groups

    if (!group) return

    def dni = parentDniFor(groupId)
    try {
        deleteChildDevice(dni)
    } catch (e) {
        log.warn "deleteGroup: could not delete parent ${dni}: ${e.message}"
    }

    try { app.removeSetting("groupButton_${groupId}") } catch (e) {}
    try { app.removeSetting("groupLabel_${groupId}") } catch (e) {}

    group.switches?.each { swId, sw ->
        ["switchLabel", "switchAction", "switchNumber"].each { prefix ->
            try { app.removeSetting("${prefix}_${swId}") } catch (e) {}
        }
    }

    log.info "Deleted group ${groupId}"
}

private boolean saveSwitch(String groupId, String switchId) {
    if (!groupId || !switchId) return false

    def label = (settings["switchLabel_${switchId}"] ?: "Button Switch").toString().trim()
    def action = (settings["switchAction_${switchId}"] ?: "pushed").toString()

    // Respect 0: only default to 1 when the value is null or empty.
    def rawNumber = settings["switchNumber_${switchId}"]
    def number
    if (rawNumber == null || rawNumber == "") {
        number = 1
    } else {
        number = rawNumber as Integer
    }
    if (number == null || number < 0) number = 0

    if (!actionOptions().containsKey(action)) {
        log.warn "saveSwitch: unsupported action ${action}"
        return false
    }

    if (!label) label = "Button Switch"

    def sw = [
        id: switchId,
        label: label,
        action: action,
        buttonNumber: number,
        childDni: childDniFor(groupId, switchId)
    ]

    def groups = state.groups ?: [:]
    def group = groups[groupId]
    if (!group) {
        log.warn "saveSwitch: group ${groupId} not found"
        return false
    }

    def switches = group.switches ?: [:]
    switches[switchId] = sw
    group.switches = switches

    groups[groupId] = group
    state.groups = groups

    log.debug "saveSwitch: saved ${switchId} buttonNumber=${number} for group ${groupId}"

    syncParent(groupId)

    log.info "Saved switch '${label}' in group ${groupId}"
    return true
}

private void deleteSwitch(String groupId, String switchId) {
    def groups = state.groups ?: [:]
    def group = groups[groupId]
    if (!group) return

    def switches = group.switches ?: [:]
    switches.remove(switchId)
    group.switches = switches

    groups[groupId] = group
    state.groups = groups

    syncParent(groupId)

    ["switchLabel", "switchAction", "switchNumber"].each { prefix ->
        try { app.removeSetting("${prefix}_${switchId}") } catch (e) {}
    }

    log.info "Deleted switch ${switchId} from group ${groupId}"
}

// ------------------------------------------------------------
// Parent device management
// ------------------------------------------------------------

private void resyncAllParents() {
    state.groups?.keySet()?.each { groupId ->
        syncParent(groupId)
    }
}

private void syncParent(String groupId) {
    def group = state.groups?.get(groupId)
    if (!group) return

    def buttonDevice = getButtonDeviceForGroup(groupId)
    def buttonName = buttonDevice?.displayName ?: "Unknown"

    // Parent device label uses the group label, not the button device name.
    def groupLabel = (group.label ?: buttonName).toString().trim()
    if (!groupLabel) groupLabel = "Unknown"
    def parentLabel = "Button Switch Parent - ${groupLabel}"

    def dni = parentDniFor(groupId)
    def parent = getChildDevice(dni)

    if (!parent) {
        try {
            parent = addChildDevice(
                "custom",
                "Button Switch Parent",
                dni,
                [
                    name: parentLabel,
                    label: parentLabel,
                    isComponent: false
                ]
            )
            log.info "Created parent device ${dni} (${parentLabel})"
        } catch (e) {
            log.error "syncParent: could not create parent device: ${e.message}"
            return
        }
    } else {
        try {
            parent.setLabel(parentLabel)
        } catch (e) {
            // ignore
        }
        try {
            if (parent.name != parentLabel) {
                parent.setName(parentLabel)
            }
        } catch (e) {
            // setName may not be available for existing devices; label still updates
        }
    }

    def switchList = group.switches?.values()?.collect { sw ->
        [
            id: sw.id,
            label: sw.label,
            action: sw.action,
            buttonNumber: sw.buttonNumber,
            childDni: sw.childDni
        ]
    } ?: []

    try {
        parent.syncConfig(groupId, appOffDelay(), switchList)
    } catch (e) {
        log.error "syncParent: could not sync to parent: ${e.message}"
    }
}

private String parentDniFor(String groupId) {
    return "bsw-parent-${app.id}-${groupId}"
}

private String childDniFor(String groupId, String switchId) {
    return "bsw-child-${app.id}-${groupId}-${switchId}"
}

// ------------------------------------------------------------
// Button command sending (called by the parent driver)
// ------------------------------------------------------------

def sendButtonCommand(String groupId, String action, Integer number) {
    def button = settings["groupButton_${groupId}"]
    if (!button) {
        button = getButtonDeviceForGroup(groupId)
    }

    if (!button) {
        log.error "sendButtonCommand: no button device for group ${groupId}"
        return
    }

    sendButtonAction(button, action, number)
}

// ------------------------------------------------------------
// Helpers
// ------------------------------------------------------------

private Integer appOffDelay() {
    def v = settings.appOffDelay
    if (v == null) return 500
    try {
        def n = v as Integer
        return n < 0 ? 0 : n
    } catch (e) {
        return 500
    }
}

private getButtonDeviceForGroup(String groupId) {
    def device = settings["groupButton_${groupId}"]
    if (device) return device

    def id = state.groups[groupId]?.buttonDeviceId
    if (!id) return null

    try {
        def list = getDevicesByIds([id as Long])
        return list ? list[0] : null
    } catch (e) {
        log.warn "getButtonDeviceForGroup: could not look up device ${id}: ${e.message}"
        return null
    }
}

private void sendButtonAction(button, String action, Integer number) {
    // Respect 0: only bail when number is actually null.
    if (!button || number == null) return

    switch (action) {
        case "pushed":
            if (button.hasCapability("PushableButton")) button.push(number)
            break
        case "doubleTapped":
            if (button.hasCapability("DoubleTapableButton")) button.doubleTap(number)
            break
        case "held":
            if (button.hasCapability("HoldableButton")) button.hold(number)
            break
        case "released":
            if (button.hasCapability("ReleasableButton")) button.release(number)
            break
    }
}

private boolean supportsAction(button, String action) {
    if (!button) return false

    switch (action) {
        case "pushed":
            return button.hasCapability("PushableButton")
        case "doubleTapped":
            return button.hasCapability("DoubleTapableButton")
        case "held":
            return button.hasCapability("HoldableButton")
        case "released":
            return button.hasCapability("ReleasableButton")
        default:
            return false
    }
}

private Map actionOptions() {
    return [
        pushed: "Pushed",
        doubleTapped: "Double-tapped",
        held: "Held",
        released: "Released"
    ]
}

private String actionLabel(String action) {
    switch (action) {
        case "pushed": return "pushed"
        case "doubleTapped": return "double-tapped"
        case "held": return "held"
        case "released": return "released"
        default: return action ?: "unknown"
    }
}