# Freefall for Android

The same assistant as on the computer: you ask, and it looks at the screen and
taps, types and scrolls for you. The brain (`src/freefall`, the same Python as
on macOS, Windows and Linux) runs **inside the app** through Chaquopy, on
`ws://127.0.0.1:<port>/v1/session`, and speaks protocol v1
(`protocol/README.md`) with platform `android`. Any model the brain supports
works: OpenRouter, OpenAI, Anthropic, Gemini, DeepSeek, Vercel AI Gateway, or
any OpenAI-compatible server (Ollama, LM Studio, vLLM...) through **Custom**.
**Demo** needs no key and only plans.

```
make apk                 # debug APK: app/build/outputs/apk/debug/app-debug.apk
make test-android        # JVM tests (protocol, gestures, session, the real brain end to end) and lint
make screenshots-android # renders the screens on the JVM and compares them with app/src/test/snapshots
```

Needs `ANDROID_HOME` (SDK 36) and a Python 3.13 for Chaquopy's build
(`FREEFALL_BUILD_PYTHON`, else `python3.13` on PATH). The build downloads the
phone's Python packages from PyPI and from chaquo.com (Pillow). Install with
`adb install app/build/outputs/apk/debug/app-debug.apk`.

## On the phone

1. Open Freefall. The introduction says what is sent and to whom, then asks
   for a model and key (stored encrypted with the Android Keystore; only the
   brain in this app reads it, and sends it only to that provider).
2. Turn on **Freefall** in Settings › Accessibility. That is how it reads the
   screen's controls and taps, types and scrolls.
3. Tap **Start** and allow screen capture (once per start; Android asks
   every time). A frosted glass pill stays on top of other apps: tap its
   status to come back, tap the mic once and speak, ■ to stop and ▶ to resume
   the stopped task. With **Keep listening** on (Settings › Voice, the
   default) the mic stays on: each thing you say runs as soon as you pause,
   one task at a time (what you say during a task runs when it ends; "stop"
   stops it), until you tap the mic again, press ■ or say "stop listening".
   Freefall does not listen while it speaks, so it never hears itself. With
   it off, the mic takes one command per tap (or hold it and let go). Freefall's
   replies and errors also show in small text under it, so a muted phone
   still shows what it said (tap the text to hide it).

Stop at once: **■** on the pill, **Stop** in the notification, or
**volume down twice** within a second (once interrupts the current step,
like Esc on the computer; Settings can turn this off). In Phone mode,
touching the screen yourself while it acts also interrupts it (you take
over). **Quit** in the notification ends the session and the brain.

## Modes

| Mode | In the app | What it does on Android |
|---|---|---|
| dry-run | Dry run | Plans and draws what it would do; touches nothing. Always the mode of Demo. |
| guide | Guide | Explains, points and draws on top of your screen; never taps. |
| background | One app | Acts only in the app you pick (Private mode), only while that app is in front: frames show only its windows (the rest is black), the element table holds only its controls, and every action is refused if another app comes in front. Android has no input that reaches an app behind another one, so unlike on the computer it does **not** act while you use something else. |
| drive | Phone | Uses the whole phone like you would. Needs the consent the app asks for once. With every screenshot the model also gets the app in front's buttons and fields as an element table (never password fields, nothing off screen), so it taps them by id (`press #N`, `type #N "..."`) instead of guessing pixels. With **Ask before acting** on, asks before sending, buying, deleting, or pressing Enter or typing where it cannot tell what has focus (confirm card on top of the screen). |

**Ask before acting** (Home, under the modes, and Settings): off is full
control: nothing is asked any more, except quitting or closing an app; the
brain's deny rules (destructive shell commands and the like) still refuse.
**Always allow** on a confirm card turns it off too. The setting is read when
a session starts, so it applies as soon as the current task ends.

Search boxes and browser address bars are reported to the brain as search
fields (from the view's class or resource id, never from visible text), so
Enter there searches without asking; Enter in any other text field asks.

Diagnostics has **Test controls** (Home, Recents, Back straight through the
accessibility service) and **Test typing**, with no model or key, and its
log lists every action with what it did or why it failed, and for every tap
what it landed on (`tap 540,1210 lands on TextView "Gallery" inside clickable ...`).

Freefall's accessibility service is declared an accessibility tool
(`isAccessibilityTool`): it is voice control for the whole phone. Android
hides the screens of apps that guard against tapjacking
(`filterTouchesWhenObscured`, Android 14+) from every service that is not a
tool, so without it Freefall could not read or type in them (a search field
"not on screen"). Diagnostics › Test controls shows whether Android applies it.

`type "..."` waits up to 1.5 s for a text field (a tap that opens a search
page takes a moment); with none at all it presses the app's search button
(an id that says search, or text starting "Search") and waits for the field
it opens. The error then says which: nothing readable in the app, the button
it pressed, or how many items it read. `open "Name"` checks that the app came
to the front; when Android ignored the launch it taps the app's icon on the
home screen or the Apps screen instead.

"Swipe left / right / up / down" is instant (no model): one swipe through
the middle of the screen, named by the finger's direction ("swipe left" shows
the next photo or home page); "scroll left / right" names the content's.
Sideways swipes flick (they lift while moving and do not pause), so pagers
turn their page; vertical scrolls pause before lifting so lists stop where
asked.

Live (the waveform button) gets its own phone instructions: taps, long
presses, `open "Name"`, the phone keys, and `swipe left/right/up/down` lines
that make the same swipe as the instant command, with no target to find.
Diagnostics' log marks every request "planner" or "Live".

"Open app library", "open the app drawer" or "show all apps" opens the list
of all apps at once (`press allapps`: home, then a swipe up).

The safety checker (the brain's decider) and its speech-to-text use the
company of the model you picked when there is a key for it: with Gemini,
`structured:gemini:<model>` and Gemini's speech-to-text, so a saved OpenAI key
without credit is not used for them. With OpenAI they stay on the brain's
OpenAI defaults; Demo uses the offline checker.

The app never widens a mode: Phone without consent falls back to One app
when an app is picked, else to Dry run; One app without an app falls back to
Dry run (`Providers.effectiveMode`, `ModeTest`).

Keys: an OpenAI API key needs API credit (platform.openai.com > Billing);
a ChatGPT plan (Go, Plus, Pro) does not include it. A Gemini key from
aistudio.google.com/apikey has a free tier. Errors from a provider are shown
with what to do first, then the provider's own words; Diagnostics shows the
speech path in use and every recognizer attempt.

Always, in every mode: password fields are painted black before a screenshot
leaves the phone, and nothing goes anywhere but the model you chose (plus
OpenAI's speech-to-text if you saved an OpenAI key for voice; otherwise the
phone's own recognizer hears you; with Gemini picked, Gemini's).

## Speed

- A whole web search in one sentence ("open the browser, go to Wikipedia and
  search for ...", "search ... on YouTube") opens its result page at once, with
  no model (`src/freefall/web_search.py`). Anything more goes to the model.
- After each action the brain waits until the screen is still, not for a fixed
  time. The pill's own animation does not count as a change of the screen.
- Live's `act` answers with the names on the new screen, so the model plans on
  them instead of waiting for the next video frame.
- With confirmations off, no model is asked to score a line. The rules that
  refuse a line, and the question before quitting or closing, stay.
- A line the phone could not do goes back to the model (up to 5 in a row). It no
  longer ends the task.
- When a Gemini model answers HTTP 429 the brain goes on with a sibling
  (`gemini-3.1-flash-lite`, `gemini-3.5-flash-lite`) on the same key: limits
  count per model (`src/freefall/providers/quota.py`).
- Diagnostics' log has `timing:` lines: how long the model took, and the screen.

## How it maps to the computer clients

| Part | Android |
|---|---|
| Screen | MediaProjection (one VirtualDisplay, resized on rotation); the accessibility screenshot when capture was not allowed |
| Controls | AccessibilityNodeInfo tree → the element table (`ax.elements`) |
| Pointer | `dispatchGesture`: tap, double tap, long press, swipe, drag with continued strokes; scroll as a swipe |
| Keys | Global actions (back, home, recents, notifications, quick settings), and on the focused field: set text, selection, IME enter, copy, cut, paste. Keys and aliases: `src/freefall/act/keys.py` (`ANDROID_KEYS`) |
| Open | URLs by intent, apps by their launcher label |
| Draw | An accessibility overlay: boxes, arrows, ink, step badges, cards, the companion dot and tap ripples |
| Voice | Auto: the phone's recognizer (each recognition service on the phone is tried in turn: default, on-device, then every installed one), and the brain's speech-to-text (OpenAI, or Gemini with only a Gemini key) when the phone's fails; each falls back to the other. Spoken answers with the phone's TTS, or Live's voice: then the mic uses the echo canceller and sends silence while the voice plays, so the model never hears itself |

## UI

Jetpack Compose with Material 3 Expressive (connected button groups, shape
morphing, the wavy progress and loading indicators, expressive motion) and
liquid glass from [Kyant's backdrop](https://github.com/Kyant0/AndroidLiquidGlass)
(Apache-2.0): blur, vibrancy and lens refraction over the moving background.
Glass needs Android 12 or later for blur and lens; on Android 11 the glass
shows as its tint.

Versions are pinned on purpose: Compose BOM 2026.06.01 with material3
1.5.0-alpha18 (the Expressive APIs; later releases need AGP 9.1 and
compileSdk 37) and backdrop 1.0.6 (2.x needs compileSdk 37). Move them
together with AGP.

Screenshots (`make screenshots-android`) use Paparazzi on the JVM. Layoutlib
draws no RenderEffect, so the goldens show glass without blur.

## Code

```
app/src/main/java/dev/freefall/android/
  core/    protocol, session, gestures, element table, lines (no Android UI; JVM-tested)
  agent/   AccessibilityService, capture, overlay (bubble, drawing, confirm), voice, foreground service, controller
  brain/   starts and stops the embedded brain (app/src/main/python/freefall_android.py)
  data/    providers, settings, encrypted keys
  ui/      Compose screens, theme, glass
```
