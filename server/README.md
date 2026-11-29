# Nana Brain server

Nana's always-on brain. Run it on a server and she keeps working when your phone is off, locked, or has no internet.
Python 3.8+, standard library only. No pip install.

Two modes, the same files:
- **Store only** (just `BRAIN_TOKEN`): notes and a task queue the phone app uses.
- **Full brain** (add `LLM_API_KEY` + `LLM_MODEL`): Nana lives on the server. She answers Telegram, runs scheduled tasks, keeps her memory, writes code and files in a workspace folder, and uses your apps through Composio. The phone app is not needed for any of it.

## Files to upload
`brain_server.py`, `nana_llm.py`, `nana_tools.py`, `nana_agent.py` (all in this folder). Start command: `python3 brain_server.py`.

## Settings (environment variables on the server)
| Name | What |
|---|---|
| `BRAIN_TOKEN` | Required. A long random secret (12+ characters). The phone app uses the same one. |
| `LLM_API_KEY`, `LLM_MODEL` | Turns the full brain on. |
| `LLM_TYPE` | `openai` (default, works with any OpenAI-style API), `anthropic` or `gemini`. |
| `LLM_BASE_URL` | Optional. For example `https://api.groq.com/openai/v1` for an OpenAI-style provider. |
| `TELEGRAM_BOT_TOKEN` | The bot from @BotFather. |
| `TELEGRAM_OWNER` | Your Telegram chat id. Or leave it empty and send `/claim <BRAIN_TOKEN>` to the bot once (then delete that message). |
| `COMPOSIO_API_KEY`, `COMPOSIO_USER_ID` | Apps through Composio (user id default `nana`). |
| `TZ_OFFSET_MIN` | Your time zone in minutes from UTC. Default 330 (India). |
| `OWNER_NAME`, `WORKDIR`, `HEARTBEAT_MIN`, `PORT`, `HOST`, `DATA_FILE` | Optional. |

Keys live only in the server's settings. They are never in this repo and never sent to the phone.

## On altare.gg
1. Make a Python server in the Altare console. Upload the four files (or clone the repo).
2. Add the settings above as environment variables. Start command `python3 brain_server.py`. If Altare gives a port, set `PORT` to it.
3. Start it. Copy the public address (for example `1.2.3.4:25565`).
4. In Nana > Settings > Connected Apps > Brain server paste the address and `BRAIN_TOKEN`. When it says the server has its own brain, the phone stops answering Telegram by itself, so the two never fight over the bot.
5. Message your bot. Done.
Check that files survive a restart. If Altare wipes the disk, put `DATA_FILE` and `WORKDIR` in a persistent folder.
The address is plain HTTP. The token protects it, so keep it long and private.

## How she behaves
- **Fast chat.** Plain chat is one quick model call. She only enters the tool loop when the message needs a tool.
- **Approval.** By default every action that changes something (write a file, run code or a command, a Composio action that is not a read, disconnect an app) sends you a message with Allow and Deny buttons. No answer in 5 minutes means no. Reading, notes, tasks and web pages never ask.
- **Autonomy, only when you allow.** `/autonomy on 2h` lets her act without asking for that time (max 24h). `/autonomy off` stops it at once. While it is on and you have set goals (`/goals ...`), she checks them every `HEARTBEAT_MIN` minutes (default 30), does the next useful step, and messages you only if she did something. Outside that window she never starts anything on her own.
- **Tasks.** Say "every morning 8 send me a summary". They run on the server and the result comes to Telegram.
- **Memory.** She keeps a note called `memory`, shown to her every time. `/forget` clears the chat history, notes stay.
- **Workspace.** Files and code live in `WORKDIR` (default `workspace`). Her file tools cannot leave that folder. Shell and Python run there with a 60 second limit and without the server's secrets in their environment.
- **Her voice.** The phone app sends your Nana persona to the server, so she sounds the same.

Commands: `/status`, `/autonomy on 2h|off`, `/goals <text>|clear`, `/tasks`, `/forget`, `/help`.

## Limits
- Phone-only things (screen control, opening apps, the browser) stay in the app. The server cannot do them.
- A shell command that you approve can do anything the server user can do. Read the approval text before you tap Allow. Autonomy mode has no such check, so use short windows.
- Text from web pages, emails and app results is treated as data, but no model is immune to prompt injection. Do not give autonomy while she reads untrusted content you do not trust.

## API (the phone uses it)
Header on every call: `Authorization: Bearer <BRAIN_TOKEN>`
- `GET /v1/ping` returns `{"ok":true,"agent":bool,"telegram":bool}`
- `GET /v1/kv?prefix=`, `GET|PUT|DELETE /v1/kv/<key>` (PUT body `{"value":"text"}`)
- `GET /v1/tasks`, `POST /v1/tasks` (`{"prompt","at"(epoch ms)|"minutes","repeat":"daily|weekly","deliver":"telegram|notify|none"}`), `DELETE /v1/tasks/<id>`
- `GET /v1/tasks/due` (store-only mode: leases a due task for the phone), `POST /v1/tasks/<id>/done`
