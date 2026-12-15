# Test notes

Write the date, the phone and the result next to each row.

## Voice typing on DeepInfra, key from a setup code (2026-12-15)

Not tested on a phone yet. Built from TurboType's claude/fireworks-voice branch, where the same
DeepInfra voice service and setup code were confirmed working on 2026-12-15.

| What to try | Expected | Result |
|---|---|---|
| No key set: in a conversation, hold the mic button | "No voice key. Set it up now? OK = yes" and the toast "Voice typing isn't set up yet" | |
| Then press OK within 5 seconds | "Set up voice typing" opens | |
| Back from that screen | Back in the conversation | |
| Then press any other key instead of OK | The offer goes away and the key works as usual | |
| Settings > Advanced > Voice Key > Scan QR setup code > Yes, scan it | Asks for the camera once, then the camera opens; OK turns the light on and off | |
| Scan the code from tools/setup-code/setup-code.html | "Save this voice key?" with one dot per character and the length; Show key shows it | |
| Save | "Voice key saved"; Settings > Advanced says "Voice Key: Set" | |
| Paste setup link (link copied first) | Same confirm box; the clipboard is empty afterwards | |
| Paste something that isn't a link | "That isn't a voice setup link…" | |
| Hold the mic button and speak (conversation, New Message, search, Add Word, signature) | Text goes in at the cursor | |
| Options > Translate on a message in another language | The English translation | |
| A wrong or revoked key | "Voice key not accepted" | |
| No signal / Wi-Fi off | "No internet" | |
| Remove voice key | Asks first; then "Voice Key: Not Set" | |
| Phone without a camera (if any) | No "Scan QR setup code" row | |
| An old TURBOTEXT_SETUP: text arrives | It shows as a normal message | |

## One voice setup for all the Turbo apps, and MDM settings (2026-12-15)

**2026-12-15, owner:** TurboType and TurboText voice typing work together.

Not tested on a phone yet. Install the newest build of all four apps (TurboType, TurboVoice, TurboText,
TurboTranslate) and open each once.

| What to try | Expected | Result |
|---|---|---|
| Remove the key everywhere, then set it in TurboText only | The other three show "Set" (open their setup screen or main screen) | |
| Dictate in TurboType, TurboVoice and TurboTranslate | Works with no setup in those apps | |
| Remove the key in TurboVoice | The other three show "Not set" | |
| Set a different key in TurboType | The others switch to it (try dictating in each) | |
| Build one app in Android Studio and the others from Releases | They still share | |
| MDM: give TurboText `voice_key` (the key or a setup link), let the phone check in | All four have the key | |
| Change the key on the phone, let the MDM check in again (same value) | The phone's key stays | |
| MDM: change `voice_key` to a new value | All four switch to it | |
| MDM: `voice_server` = `https://api.deepinfra.com/v1/openai`, `speech_model` = `openai/whisper-large-v3-turbo` | Dictation still works | |
| MDM: clear `voice_server` | Back to the built-in service; dictation works | |
| Look through every screen | No "DeepInfra" anywhere on the phone | |

## Captions on contact cards and files, emoji highlight, faster incoming texts (2026-12-15)

**2026-12-15, owner:** the changes work on the phone.

| What to try | Expected | Result |
|---|---|---|
| Receive a contact card with a message | The message shows under "Contact card" | |
| Receive a file (PDF etc.) with a message | The message shows under the file name | |
| If the file's message still doesn't show | Save a bug report: it lists that message's parts (`Mms: received id=… parts: …`) | |
| Open the emoji picker (* past ALL CAPS), Dark and Light | The chosen emoji sits in a colored box with an outline and is a little bigger | |
| Conversation open, someone texts you | The bubble appears almost at once | |
| Conversation list open, someone texts you | That conversation jumps to the top, bold, almost at once | |
| Phone closed or app in the background, someone texts you | Notification, sound and outer screen as before | |
