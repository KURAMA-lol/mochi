# Nana - floating chibi AI companion for Android

Nana (LivLiv character, rendered with LivLiv Player) floats over all your apps, wanders around, and talks to you (text or voice) through **any AI APIs you plug in**, with an advanced routing hub.

## Features
- Floating character (Nana, moods: happy / shy / sad / angry / sleepy / smug / excited), walks, sits, sleeps, waves
- Drag her anywhere, tap to chat, long-press to pat her
- Call her out: notification button, Quick Settings tile, home-screen icon "Call Nana"
- Voice input (speech recognizer) and spoken replies (cute high-pitch TTS)
- **API hub**: OpenAI-compatible (OpenAI, Groq, OpenRouter, DeepSeek, Together, Mistral, Cerebras, Ollama/local, your own wrappers), Anthropic, Gemini
- **Routing**: priority+failover, round-robin, random, weighted, fastest (learns latency); rules by regex / length / voice -> prefer a tag or provider; retries; circuit breaker with cooldown; route tester; per-provider stats
- Personality prompt, name, size, voice all editable

## Connected Apps (plugins)
Settings > Setup > Connected Apps has one card each for Telegram, Composio and the Brain server. Code: `app/src/main/java/com/sahil/chibi/plugins/`. Every app is one file that implements `Plugin`; add it to `PluginManager.all`.

Secrets are typed into the app on your phone and stored encrypted (AES-GCM, key in the Android Keystore). They are never put in the build, because the APK is public. `.env.example` lists the names of the values.

### Telegram
1. In Telegram open @BotFather, send `/newbot`, copy the token.
2. Paste it in the Telegram card and tap Connect (checked with `getMe`).
3. Message your bot. Nana answers with your chat id (once auto-reply is on). Put it in "Your chat id" and tap Save.
4. Turn on "Auto-reply" to chat with Nana from Telegram. Only your chat id gets answers.
Sending to yourself never asks for Allow. Nana only replies to you or to a task you scheduled.

### Composio (hundreds of apps)
1. Open dashboard.composio.dev, your project, AI clients (MCP, https://connect.composio.dev/mcp) and copy the consumer key. No REST API key is used.
2. Paste it in the Composio card and tap Connect. Nana learns Composio's tools from the MCP server herself.
3. Tell Nana "connect gmail" (or calendar, github, slack, notion, drive...). Sign in once in the browser.
4. Then just ask: "what is unread in my mail", "add a meeting tomorrow 4pm". Reading is silent; anything that changes something shows an Allow card.

### Scheduled tasks
Say "every morning at 8 send me the news on Telegram" or "in 30 minutes check my battery". Tasks on the phone run while Nana's background service is on (it starts at boot, and its small notification shows while it is needed). Results go to Telegram if connected, otherwise a notification. "List my tasks" and "cancel task x" work too.

### Brain server (Nana on a server)
The server lives in its own repo: github.com/KURAMA-lol/nana-brain. Connect that repo to Altare, set the environment variables from its README, then enter the address and token in the Brain card. With "Share my AI providers" on, the server uses the same providers as this app. With a provider it answers Telegram by itself, runs tasks, writes code and files, uses your apps through Composio, and has a web dashboard (the card has an "Open dashboard" button), all while your phone is off. Actions ask you with Allow/Deny unless you switch autonomy on for a set time.

## Credits
Characters: LivLiv (livliv.ai). Nana is used under the LivLiv Featured Characters License (personal, non-commercial). The CI build downloads her and LivLiv Player (Apache-2.0) from github.com/livliv-dev/player; they are not stored in this repo.

## Build
GitHub Actions builds the APK on every push and publishes it at Releases > latest-build > mochi.apk.
The app is signed with a fixed key (app/debug.keystore) so every build installs as an update.

### Several brain servers
In the Brain card you can add backup server addresses (comma separated, same token). The app talks to whichever one is up and is the leader, switches by itself when it goes down, and shares your AI providers with all of them. The servers decide the leader among themselves; see the nana-brain README.
