# Android app

A native client for the qwen-chat gateway: the same chats, replies that keep going while the phone
is locked, thinking levels, and start / switch / stop of the model. No browser involved.

- Plain Java against the Android platform. The only library is commonmark-java (Markdown parsing,
  three jars in `libs/`, checksums in `libs/SHA256SUMS`). No AndroidX, no Google services, no Gradle.
- Permissions: internet, what Android needs for the "reply is done" notification (notifications,
  foreground service), and "display over other apps" for the optional bubble of the assistant
  panel, which does nothing until you allow it in Android's settings. No analytics, no crash
  reporting, no push service, nothing in backups.
- The server address is typed in on first start; nothing about any server is built into the APK.
- HTTPS only. Plain http is accepted for `127.0.0.1` / `localhost` alone, which is how the app is
  tried over a USB cable.
- The session and an optional client certificate are stored encrypted with a key held by the
  phone's keystore.
- Model text is turned into native views; nothing is rendered as HTML and images are never fetched.
- Every text field asks the keyboard not to learn from, or keep a history of, what is typed
  (`IME_FLAG_NO_PERSONALIZED_LEARNING`). It is a request: the keyboard app decides whether to honour it.

Runs on Android 8.0 and later. Tested on Android 15 (emulator, stock AOSP image) and in daily use on a Pixel 9 Pro XL.

## Build

Needs a JDK (17 or newer) and three parts of the Android SDK: `platforms;android-36`,
`build-tools;36.1.0`, `platform-tools`. `env.sh` holds the paths; set `JAVA_HOME` to the JDK and, if the SDK is not in `~/Android/Sdk`, `ANDROID_SDK_ROOT`. The signing key and its password never live in this repository.

    ./build.sh          # -> build/qwen-chat-<version>.apk, signed

The first build creates the signing key in `$QWEN_CHAT_KEYDIR` (default `~/.config/qwen-chat/android/`; set the variable to keep it elsewhere) (`signing.p12` and its
password file). Keep a copy of both: Android only installs an update over the app when it is signed
with the same key. Without the key the app has to be removed and installed again, which also
removes its stored session and certificate.

`build.sh` also runs `check-api.py`, which reads the finished `classes.dex` and fails the build if
anything in it calls an Android API newer than the oldest supported version.

For a new version raise `NAME` and `CODE` in `src/local/qwenchat/Version.java`.

## Install

Over USB with debugging turned on:

    adb install -r build/qwen-chat-<version>.apk

Or copy the APK to the phone and open it there; Android asks once to allow installs from the app
used to open it.

## First start

1. Server address: the https address of the proxy in front of the gateway.
2. Password: the one set with `qwen-chat set-password`.
3. Client certificate: only when the proxy demands one (mutual TLS). Choose the `.p12` file and
   give its password. A file made by a current OpenSSL was read fine on Android 15; if an older
   Android refuses a file despite the right password, export it again with
   `openssl pkcs12 -export -legacy ...` (not tested here).

To try it at the desk without any proxy:

    adb reverse tcp:8642 tcp:8642      # the phone's port 8642 now reaches the gateway
    # server address in the app: http://127.0.0.1:8642

## Using it

- **Commands.** A line that starts with `/` and a known name is a command. While it is typed, the
  matching ones float in a list above the message box, the best match marked: tap one, or take the
  marked one with Enter or the send button. Back, or a touch beside the list, puts it away and
  leaves what was typed; a tap on the message box brings it back. The commands: `/new`, `/model [short|everyday|desk|full|off]`, `/think [level]`, `/instructions [text|clear]`,
  `/web [ask|on|off]`, `/tools`, `/skill name`, `/context`, `/compact [what to attend to]`, `/redo`, `/stop`, `/prompts`. Anything else that starts with `/` (a path, say) is sent as a message.
- **Saved prompts.** Text kept on the server under a name (Settings, or `/prompts`). `/name` puts it
  in the message box; sending `/name more text` sends the prompt followed by your text.
- **Files.** The paperclip, or "Share" from another app, attaches text files (UTF-8, up to 1 MB each,
  20 per message). They are sent to the model as named blocks in front of the message; the chat shows
  their names. Images and PDFs are not supported.
- **Web search.** If the server allows it, "Web: off" under the message box (or `/web ask`) lets the
  model ask to search the web in that chat. Its request is shown with the exact words; nothing is
  searched until you tap Allow. "Always in this chat" (or `/web on`) stops the asking for that chat.
  If the app is off the screen, a notification says the model is asking. Each search is listed under
  the reply; tap it for the sources. The search is made by your server, not by the phone.
- **Tools.** "Tools" under the message box (or `/tools`) lists what your server offers the model:
  web search, running code, skills, tool servers. Each is Off, Ask or Allow for the open chat;
  Settings → "Tools in new chats" chooses what a new chat starts with (nothing, until you choose).
  With Ask the reply waits and shows what the model wants to do before it happens: the whole script
  for a code run, the values passed for a tool. "Always in this chat" stops the asking for code in
  that chat; for a tool server it covers only the one tool you were asked about, and the sheet
  shows which tools no longer ask, with "Ask again". Every call is listed under the reply; tap it
  for what was run or passed and what came back.
- **Running code.** Scripts run on your server in a box with no network and none of your files
  (the main README says exactly what the box is). The phone runs nothing.
- **Skills.** Your own instructions for a kind of task, kept in a folder on the server. With skills
  on in a chat the model loads the one that fits by itself. `/skill name` sends a skill's
  instructions along with your next message, whether or not skills are on.
- **While a reply is being written.** Type the next message and tap the send button that appears
  beside Stop: it waits above the message box and is sent when the reply is done. "Send now" on a
  waiting message (or a long press on the send button) ends the reply where it is and sends it
  at once; the cross takes it back into the message box. Stopping a reply holds what is waiting.
- **Pins.** Long-press a chat in the list (or open the chat's sheet) to pin it; pinned chats stay
  at the top of the list.
- **Context.** Tap the context figure under the message box (or `/context`) to see what fills the
  model's window: instructions, your messages, attached files, replies, web search results, the
  thoughts of the last reply, and what is left. The sizes are counted by the model's own tokenizer.
- **Long conversations.** When a conversation no longer fits, the model writes notes on its older
  part and works from those and the newest messages; a line in the conversation shows where the
  notes end and opens them. `/compact`, or the button in the context sheet, does it at once, and
  what is typed after `/compact` says what the notes should attend to. The notes can be dropped
  again; the messages are never deleted. Settings can turn this off, in which case the oldest
  messages are left out instead.
- **Location.** When the server has it on, "Tools" has Location (Off / Ask / Allow) and the choice between the
  nearest town and exact coordinates. The position comes from Android's `LocationManager` (no Play services
  code in the app), asked for only when the model asks and the app is open. Android's permission question comes
  the first time: approximate, or precise when exact coordinates are chosen. On most phones Android's own
  network location is a Google service; that is the phone's doing and can be turned off in Android's settings
  ("Location accuracy"), after which satellites are used.
- **A sleeping model.** If the model server unloads the model when idle, the chip at the top says
  "asleep". Send as usual: the reply shows "Waking the model…" until it is loaded again. Looking at
  chats, the model sheet or the context sheet does not wake it.
- **Deleting chats.** The cross at the end of a row in the list of chats, or a long press on the row.
  A chat's work folder for code runs is deleted with it.
- **Assistant.** The app can be the phone's digital assistant (Android Settings → Apps → Default
  apps → Digital assistant app; the app's own Settings say whether it is, and open that page). The
  assistant gesture then brings up a message box that floats above the bottom edge, over whatever
  is on the screen; it does not look at the screen underneath. The edges of the screen light up for
  a moment when it comes up, and the outline of the box turns in colour while the model is working.
  The conversation is a card above the box: pull its top down to put the panel away, up to open the
  chat in the app (so does the icon at the left of the box). Every time the panel comes up it starts
  a new chat, which is also in the app afterwards.
  - *Tools.* Chats started from the panel begin with the tools chosen for new chats; a request
    to run code or use a tool is shown in the panel like in the app.
  - *Web search.* If the server allows it, the model has to ask before each search, unless your
    message itself asks for one in plain words ("search the web for …", "look up …", "google …");
    the small button above the box says which applies before you send, and a tap on it changes it.
    That permission holds for the one reply.
  - *Selected text.* Select text in another app and choose "Ask Disconnect" from the menu that
    appears (often behind its ⋮). The panel comes up over that app with the text held above the
    box; type a question, or send the text alone. The chat is named after the question. Apps that
    draw their own selection menu may not offer it.
  - *Thinking level.* The "Thinking" button above the box sets how hard the model thinks for chats
    started from the panel. It is kept apart from the level used in the app, so quick questions
    can use a lower one and be answered sooner.
  - *Clipboard.* When there is text on the clipboard, "Paste clipboard" appears above the box. The
    panel only asks Android whether there is text; the text is read when you tap.
  - *Bubble (off by default).* Settings → Assistant panel → "Tap beside the panel". With it on, a tap
    beside the panel keeps a chat that has something in it as a small bubble at the edge of the
    screen: its ring turns while the reply is being written and a dot appears when there is
    something to read. A tap brings the panel back with the same chat; drag the bubble to move it,
    or to the cross at the bottom to remove it. It needs Android's "Display over other apps" for
    this app, which the setting takes you to; without that it stays off and a tap beside the panel
    closes it, as the Back key and the cross always do.
- **Formulas.** Maths the model writes as LaTeX (`$…$`, `$$…$$`, `\(…\)`, `\[…\]`) is drawn:
  fractions, roots, sums and integrals with limits, matrices, cases, aligned equations. Inside code
  spans and code blocks nothing is drawn; the formula stays as typed. Long-press a formula that
  stands on its own line to copy its LaTeX. What cannot be read is shown as text. Amounts of money
  such as `$5 and $10` are left alone.
- **Notification.** If the app leaves the screen while a reply is being written, a small foreground
  service keeps following it and shows a notification when it is done. It talks only to your server.
  Can be turned off in Settings.

## Testing in an emulator

The emulator reaches a gateway on the build machine the same way (`adb reverse`). To try the HTTPS
and client-certificate path against a throwaway proxy whose certificate no phone trusts, make a
test build that also trusts that one certificate authority:

    QWEN_CHAT_TEST_CA=/path/to/test-ca.crt ./build.sh     # -> build/qwen-chat-<version>-test.apk

That build is debuggable and is not meant for the phone.

## Sources

    src/local/qwenchat/
      App.java            shared objects (storage, network client)
      Api.java            HTTP calls, sign-in cookie, client certificate, the event stream of a reply
      Prefs.java          what the app remembers; encryption with the Android keystore
      SetupActivity.java  server address, password, certificate
      MainActivity.java   conversation, composer, chat drawer, model status
      MessageView.java    one message: bubble, thoughts, notes, actions
      MarkdownView.java   Markdown as native views, redrawn block by block while a reply streams
      Highlighter.java    small code colourer
      Sheets.java         model, chat, settings and saved-prompt panels
      ContextSheet.java   what fills the context window, part by part
      AssistActivity.java the panel shown over other apps when this is the phone's assistant
      BubbleService.java  the panel put away as a bubble at the edge of the screen (optional)
      Glow.java           the light of the panel: screen edges, and the ring around box and bubble
      Web.java            when a message itself counts as permission to search
      Tex.java            formulas: finds LaTeX outside code and draws it on a Canvas (no web view, no library)
      Commands.java       the "/" commands and what is offered while typing one
      Attach.java         reading a picked or shared text file
      ReplyService.java   follows a reply while the app is off the screen, then notifies
      Ui.java  Msg.java  Version.java
    res/                  colours (light and dark), icons, network and backup rules
