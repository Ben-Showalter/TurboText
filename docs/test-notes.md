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
