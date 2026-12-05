/**
 *  Voice Monkey Routine Button Component (Push Button Only)
 */
metadata {
    definition (name: "Voice Monkey Routine Button", namespace: "custom", author: "AI Assistant") {
        capability "Momentary"
    }
}
def push() { parent.childPushRoutine(this) }
