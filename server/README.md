# Nana Brain server

A small always-on server for Nana. It keeps notes (key and value) and a queue of scheduled tasks. Python 3.8+, standard library only, one file: `brain_server.py`.

## Run
```
BRAIN_TOKEN=a-long-random-secret python3 brain_server.py
```
Env: `BRAIN_TOKEN` (required, 12+ characters), `PORT` (8080), `HOST` (0.0.0.0), `DATA_FILE` (brain.json).

## On altare.gg
1. Make a Python server in the Altare console and upload `brain_server.py` (or clone this repo).
2. Set the environment variable `BRAIN_TOKEN` and the start command `python3 brain_server.py`. If Altare gives you a port, set `PORT` to it.
3. Start it and copy the public address (for example `1.2.3.4:25565`).
4. In Nana > Settings > Connected Apps > Brain server paste the address and the token.
Check that the files stay between restarts: if Altare wipes the disk, point `DATA_FILE` at a persistent folder.
The address is plain HTTP. The token is the only protection, so make it long and never share it.

## API
Header on every call: `Authorization: Bearer <BRAIN_TOKEN>`
- `GET /v1/ping`
- `GET /v1/kv?prefix=`, `GET|PUT|DELETE /v1/kv/<key>` (PUT body `{"value":"text"}`)
- `GET /v1/tasks`, `POST /v1/tasks` (body `{"prompt","at"(epoch ms)|"minutes","repeat":"daily|weekly","deliver":"telegram|notify|none"}`), `DELETE /v1/tasks/<id>`
- `GET /v1/tasks/due` (leases a due task for 10 minutes), `POST /v1/tasks/<id>/done`

Nana asks `/v1/tasks/due` every minute while she runs on the phone, does the task and sends the result.
