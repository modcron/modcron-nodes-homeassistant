# modcron-nodes-homeassistant

Home Assistant nodes for [Modcron](https://github.com/modcron): **Home Assistant In** (what happens in a Home Assistant: state changes and events, one Modcron message each) and **Home Assistant** (call an action, read states, fire an event, render a template). Plugin id `modcron-nodes-homeassistant`. The words the plugin uses are in [GLOSSARY.md](GLOSSARY.md).

| Node type | Name | What it is |
|---|---|---|
| `home-assistant-in` | Home Assistant In | a trigger: listens over Home Assistant's WebSocket API |
| `home-assistant` | Home Assistant | one operation per Modcron message, over Home Assistant's REST API |
| `home-assistant` (service) | Home Assistant | the service: the address and a long-lived access token |

**Status: beta.** The plugin has **not yet been tried against a real Home Assistant**. Its tests run against a stand-in (a local server that follows Home Assistant's documented WebSocket and REST messages), and no real Home Assistant is ever called by them. Try it against yours and tell us what you find.

## How it is built

- **On the plugin kit.** The REST calls go through [modcron-plugin-kit](https://github.com/modcron/modcron-plugin-kit)'s `KitHttp` (the server's proxy and trust, timeouts, answer caps, secrets blanked, **no resend once sent**). The WebSocket is the one the Modcron server makes for a node (`host.webSocket().connect`), so it is counted in the server's connections share and goes through its proxy and trust. The kit is shaded into the jar and relocated under `com.modcron.nodes.homeassistant.kit`. No other library is bundled.
- **Needs Node API 0.7.**
- **Build:** Java 26 or newer, Maven, the Node API and the plugin kit in your local Maven repository. `mvn verify` runs the tests, which need Modcron's engine and test harness.

## The service (`home-assistant`)

Make a **long-lived access token** in Home Assistant: your profile, *Security*, *Long-lived access tokens*, *Create token*. It acts as the user who made it, so make it for a user that may do only what your flows need. Under Services create a **Home Assistant** service and pick it in each node's *Home Assistant* field. Nodes hold no token.

| Field | Meaning |
|---|---|
| Address | `http://homeassistant.local:8123`, or `https://…`, with a path if a proxy serves Home Assistant under one. No user, password or query in it. The WebSocket address is made from it (`ws://…/api/websocket`). |
| Access token | A secret field: kept in the server's encrypted secrets file, never shown again, never in a log line, an error, an alarm or a Modcron message. A new token is used from the next connection or message on, with no reset. |
| Don't check the server's certificate | For an `https://` address whose certificate cannot be put among the server's trusted ones (self-signed). Anyone on the network path could then read or change what is sent, the token included; the draft check and the node log say so. |

## Home Assistant In

*Listen for* **state changes** or **events**.

**State changes** (the default). One Modcron message per change of an entity's state.

| Setting | Meaning |
|---|---|
| Entities | Ids (`light.kitchen`) or patterns (`light.*`, `sensor.*_power`; `*` is any run of characters, `?` one). Empty: every entity (the draft check warns). |
| Send when | **state**: only when the state itself changes (`on` to `off`, `21.5` to `21.7`). **state or attributes**: also when attributes change, optionally only the ones named in *Only these attributes*. |
| From state, To state | Only changes from or to this state (`off`, `on`, `unavailable`). |
| Attributes equal | Only changes after which these attributes have these values (`device_class` = `motion`). Compared as text. |
| Seconds between messages | The rate limit, per entity (below). 1 by default; 0 sends every change. |

The message payload:

```json
{
  "kind": "state_changed",
  "entityId": "light.kitchen", "domain": "light",
  "state": "on", "previousState": "off",
  "attributes": { "brightness": 200, "friendly_name": "Kitchen" },
  "changedAttributes": { "brightness": { "from": 0, "to": 200 } },
  "lastChanged": "2026-12-09T10:00:02+00:00", "lastUpdated": "2026-12-09T10:00:02+00:00",
  "firedAt": "2026-12-09T10:00:02+00:00", "origin": "LOCAL",
  "context": { "id": "…", "userId": null, "parentId": null },
  "coalesced": 0
}
```

An entity that appears has `"added": true` and no `previousState`; one that is removed has `"removed": true` and no `state`. The `context` says who or what caused the change (a user, an automation).

**Events.** The events of one type on Home Assistant's event bus (`call_service`, `automation_triggered`, `zha_event`, one of your own), optionally only those whose data has given top-level keys with given values. Payload: `{kind: "event", eventType, data, origin, firedAt, context}`. **Events are never merged and never rate limited**: each is its own message.

### The rate limit

A busy Home Assistant can change one entity many times a second (a power meter, a presence sensor). For each entity, at most one state change is sent in *Seconds between messages*: a change after a quiet while is sent at once; changes inside the time are **merged into the latest**, which is sent when the time is up, and says how many it merged (`coalesced`). The entity's final state is therefore never lost, but its in-between states are, as many as the limit merges. Entities are limited each on its own. Set 0 to send everything.

### What it keeps in memory

Home Assistant In keeps a few small things, bounded whatever Home Assistant does:

- the **last 15,000 entities heard** (the least recently heard are forgotten: their next change is sent at once, as for any entity quiet for the window), each with a time stamp, to tell a repeat from a new change;
- **at most 1,000 state changes held back, 512 KB of text in all**. A change that finds no room is dropped and counted in the node log (the first 10, then every hundredth);
- the last 1,024 events, to tell a repeat from a new event.

It asks the server for 4 MB of working memory for this when it starts. If the server has none to give, it says so in the node log and holds nothing back: each change is then sent at its turn or dropped.

### When the connection is lost

- **It connects again** after 1, 2, 4 … up to 60 seconds, signs in and subscribes again. After 3 failed tries in a row it raises its alarm ("Not connected since …: <why>. Trying again in … s"); the alarm and the waits start again from 1 second once a subscription has stood for 30 seconds.
- **A silent connection** is found: after 30 seconds with nothing from Home Assistant it sends a ping, and if no answer comes in 15 seconds it closes the connection and connects again. Each step of connecting (the connection, the request for the token, the answer to it, the answer to the subscription) has 15 seconds.
- **A refused access token** raises the alarm at once, in words ("Home Assistant refused the access token (…): make a new long-lived token and put it in the Home Assistant service"), and is asked again after 5, 10, 20 … up to 300 seconds. It never fails the trigger: a wrong or expired token is for the user to mend. The service's token is read again at each try, so a new one is used without a reset.
- **A subscription Home Assistant refuses** (the token's user may not listen) is said in words, with the user's role as the likely cause.
- **Nothing is sent twice.** Each entity remembers the time stamp of its last change; a frame with the same stamp again is a repeat and is not sent. Frames of a connection that has been replaced are ignored. The same goes for events (by their time, context and text).
- **Catch-up after a gap.** Home Assistant does not replay what happened while the connection was down. So after a *reconnect* (not at the first connection) the node reads the current states (`GET /api/states`) and sends those that differ from the last state it sent for that entity, each with `"catchUp": true`, `previousState` null and no `changedAttributes`. With *Entities* named, every matching entity is covered; with none named, only entities heard before (guessing at every entity of a Home Assistant would flood the flow). *To state* and *Attributes equal* apply; with *From state* set nothing is sent, as what the entity was before the gap is not known. **Several changes inside the gap are one: the latest.** At most 1,000 are sent in one catch-up; if more changed, the node log says how many were not sent. If the states cannot be read, the node log says so, in words. What the node last sent (the entity id and a hash of its last_updated, for the 1,000 most recently heard entities) is saved in the node's context every 10 seconds and at once when it stops cleanly, so a **restart of the server, an upgrade or a redeploy also catches up** after connecting. After a crash (not a clean stop) the last few seconds' changes may be sent again, marked `catchUp: true`. The first start after install has nothing saved and sends nothing old. If the server's context is full, the node log says that the gap will not be caught up after a restart.
- **A busy flow:** when the flow cannot take a message, the message is dropped, the node log says why (once in 10 seconds at most) and the alarm says how many were dropped since when; it ends when a message is taken again.
- **Disabled, reset, redeployed:** the connection is closed, and a new one is made when the node runs again.

## Home Assistant (operations)

| Operation | What it does |
|---|---|
| **call action** | Runs an action (what Home Assistant used to call a *service*): *Action* (`light.turn_on`), the *Entities*, *Areas* and *Devices* it is for, and *Data* (a JSON object). The result is the list of states the action changed. With *Return response* the result is `{changed_states, service_response}`, for the actions that answer (`weather.get_forecasts`, `calendar.get_events`). Entity ids in *Data* (`entity_id`) or in *Entities*, not both. |
| **get state** | One entity's state, attributes, times and context. An entity Home Assistant does not know: "Home Assistant has no entity 'sensor.nope'". |
| **get states** | Every entity's state, or those matching *Entities* (ids or patterns) and *Domains*. Home Assistant gives all states in one answer. Whether the node can read it depends on the server's memory and on what else it holds: a parsed answer takes several times its text, and there is less room while Home Assistant In or another node holds memory. When the server has no room for the answer now, the node gives an error in words. An answer over 60 MB is refused in words, whatever the filters: they are applied after the answer is read. Then use *get state* for single entities, or *render template* to pick out only what you need. |
| **fire event** | Puts an event on the event bus: *Event type* and *Data*. |
| **render template** | Has Home Assistant render a Jinja template: `{{ states('sensor.temp') | float }}`. **The template is Home Assistant's, not a Modcron path:** Modcron fills nothing into it. Give values through *Variables* (a JSON object, whose own `{{path}}` texts Modcron fills in). *Result as JSON* reads the rendered text as JSON (use `| tojson`). |

**{{path}} in Data and Variables.** A text that is nothing but one `{{path}}` becomes the value there **with its own type** (`"brightness": "{{payload.level}}"` sends a number if `payload.level` is one); in any other text the value is put in as text.

**Results** go under *Result path* (default `payload.homeassistant`). **Errors** come out of the error output in words: "Home Assistant answered 404: …", "Home Assistant did not accept the access token (401)…", a template error with Home Assistant's own text.

**Retries (the kit's house rules).** A 429 is waited out. A read (get state, get states) is tried again after a 502, 503, 504, a timeout or a lost connection. **A call that changes something (call action, fire event) and the render template call are never sent again once they may have reached Home Assistant**: after a lost connection or a timeout the error says "the request may or may not have been carried out (not repeated, as it is not safe to repeat)" and the flow decides.

**Simulate.** Nothing that changes anything is sent: *call action* and *fire event* give `{simulated: true, wouldSend: {method, path, body}}` (never the token). The reads (*get state*, *get states*, *render template*) do run, as they change nothing.

## Checked against a stand-in; to be confirmed on a real Home Assistant

The tests run against a stand-in on one local port that follows Home Assistant's documented messages: the WebSocket handshake (`auth_required`, `auth`, `auth_ok`/`auth_invalid`), `subscribe_events`, `result`, `event`, `ping`/`pong`, and the REST routes `/api/states`, `/api/states/<id>`, `/api/services/<domain>/<action>` (with `?return_response`), `/api/events/<type>` and `/api/template`. What a real Home Assistant adds is not covered: its exact texts for refusals, how a proxy in front of it treats WebSockets, and behaviour with thousands of entities. The first things to look at on a real one: a state change with attributes arrives with the shape above; a restart of Home Assistant makes the node alarm and then recover; *get states* on a large installation is read whole, or gives an error in words if the server has no room for it now.

## Tests

`mvn verify`. They cover: the stand-in's message shapes both ways; entity ids and patterns; attribute, from, to and data filters; the rate limit (the first at once, the latest at the window's end, each entity alone); events never merged; a dropped connection made again after the waits, with the alarm after 3 failures and its end after 30 seconds; a silent connection found by a ping; a refused token in words, asked again slowly and never crashing; the catch-up after a gap; no repeat after a reconnect; disable, enable and restart; every operation; a refused token and a missing entity in words; **no resend of a call that changes something**; the token nowhere in a result, log, alarm or error; simulate sending nothing; and, in a JVM at `-Xmx128m` with the working memory a server of that size has (`SmallServer`), a burst of 30,000 changes of 7,000 entities heard while one `get states` of about 0.7 MB is answered whole and one of 12 MB is refused in words.

## Licence

Apache License 2.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE). Copyright 2026 Luumo Factory Limited.
