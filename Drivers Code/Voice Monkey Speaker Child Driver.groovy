/**
 *  Voice Monkey Speaker Device Component (Custom Text + Voice Dropdown Menu Layout)
 */
metadata {
    definition (name: "Voice Monkey Speaker Device", namespace: "custom", author: "AI Assistant") {
        capability "SpeechSynthesis"
        capability "Notification"
        command "deviceNotification", ["String"]
        
        // CUSTOM OVERRIDE OVERLAY: Exposes exactly two clean parameter inputs (Text and Voice Menu Dropdown)
        command "speak", [
            [name:"Speech Text*", type: "STRING", description: "Text phrase Alexa will say out loud"],
            [name:"Voice Name", type: "ENUM", constraints: ["Brian", "Amy", "Emma", "Nicole", "Russell", "Justin", "Kendra", "Joey"], description: "Select the Alexa voice override profile"]
        ]
        
        command "playAnnoucement", [
            [name:"Message to announce*", type: "STRING", description: "What Alexa will announce out loud"],
            [name:"Text to Display*", type: "STRING", description: "Text that appears visually on your Echo Show"],
            [name:"Set Volume*", type: "STRING", description: "Not Used with Voice Monkey"],
            [name:"Restore Volume*", type: "STRING", description: "Not Used with Voice Monkey"]
            
        ]                   
    }
    preferences {
        input(name: "clearSeconds", type: "enum", title: "How many seconds to keep the text on the screen with Show Text", description: "Needs a Clear Screen Routine in Voice Monkey",options:[5:"5",7:"7",10:"10",15:"15",30:"30",45:"45",60:"1 Minute",300:"5 Minutes",900:"15 Minutes",0:"Until Timeout"], defaultValue: "5",required:true)
    }        
}

/**
 * Custom Text + Voice Name Method Executor
 * Maps parameters directly down to your parent's stable advanced voice endpoint handlers
 */
def speak(String txt, String voiceName) {
    if (voiceName && voiceName.trim() != "") {
        def tokenStr = parent.getSetting("apiToken") ?: ""
        def id = getDataValue("monkeyDeviceId")
        
        if (id && tokenStr) {
            log.info "CHILD speak executing advanced voice engine override: voice=${voiceName}, txt=${txt}"
            def payload = [
                token: tokenStr.trim(),
                device: id,
                speech: txt,
                voice: voiceName.trim()
            ]
            parent.sendApiRequest("announce", payload)
        } else {
            log.error "CHILD advanced speak failed: Missing configuration links!"
        }
    } else {
        parent.childSpeak(this, txt)
    }
}

// Standard baseline fallback signature hook called by general Hubitat apps
def speak(String txt) { 
    parent.childSpeak(this, txt) 
}

// Built-in App Background Framework Overloads (Preserved strictly as quiet system fail-safes)
def deviceNotification(String txt) { parent.childSpeak(this, txt) }
def speak(String txt, volume) { parent.childSpeak(this, txt) }
def speak(String txt, volume, String voice) { parent.childSpeak(this, txt) }

/**
 * Handles text-to-screen announcements and delegates the reset to the parent method after a runIn delay.
 * setVol and restoreVol are placeholders for compatability with Echo Speaks commands as drop in
 */
def playAnnoucement(String alexaVoiceSpeech, String screenDisplayText, String setVol, String restoreVol) {
    def id = getDataValue("monkeyDeviceId")
    screenDisplayText = alexaVoiceSpeech
    if (!id) {
        log.error "CHILD playAnnoucement failed: Missing monkeyDeviceId link!"
        return
    }
    
    def tokenStr = parent.getSetting("apiToken") ?: ""
    
    def payload = [
        token: tokenStr.trim(),
        device: id,
        speech: alexaVoiceSpeech, 
        text_display: screenDisplayText
    ]
    parent.sendApiRequest("announce", payload)
    
    if (settings?.clearSeconds != "0") {runIn(settings?.clearSeconds.toInteger(), "callParentClearMethod")}
}

def callParentClearMethod() {
    parent.parentFindAndPushClearButton()
}
