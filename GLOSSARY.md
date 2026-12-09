# Glossary

The words the Home Assistant plugin uses in its code, help texts, errors and docs. Modcron's own words (node, trigger, flow, service, alarm, simulated, working memory) mean what the Modcron Node API says they mean. The plugin kit's words (outage, refused sign-in, no resend once sent, answer cap, try) mean what the [plugin kit's glossary](https://github.com/modcron/modcron-plugin-kit/blob/main/GLOSSARY.md) says.

**Action** — What a Home Assistant runs on request: `light.turn_on`, `script.my_script`, `notify.notify`: a domain, a dot and a name. Home Assistant's own word since 2024 (before that it said *service*). _Avoid_: service (Modcron's *service* is the Home Assistant service below), service call.

**Alarm (Home Assistant In)** — The node's one alarm while it is in trouble: not connected (its text says since when and why), a refused access token, or a backed-up flow. _Avoid_: error, failure (a refused token is an alarm, never a crash).

**Attributes** — The details Home Assistant keeps with an entity's state (a light's `brightness`, a sensor's `unit_of_measurement`). A change of attributes alone is not a *state change* unless Send when says so. _Avoid_: properties, fields.

**Coalesced** — The number of earlier state changes of an entity that were merged into the one a message carries, by the rate limit. 0: none were. _Avoid_: skipped, dropped (a *dropped* change is one that found no room or a busy flow).

**Context** — Home Assistant's record of what caused a change or an event: its own `id`, the `userId` of the person and the `parentId` of the context that led to it. _Avoid_: trigger, source.

**Entity** — One thing Home Assistant keeps a state for, with an id of a domain, a dot and a name: `light.kitchen`. _Avoid_: device (a device has entities), sensor (only one domain).

**Event** — Something put on Home Assistant's event bus, with a type and data: `call_service`, `automation_triggered`, one of your own. Never merged and never rate limited. _Avoid_: state change (a state change is one kind of event, `state_changed`, which this plugin treats on its own).

**Home Assistant service** — The Modcron service of type `home-assistant`: the address and the long-lived access token. Nodes name it and hold no token. _Avoid_: connection, account, instance (in texts).

**Pattern** — An entity id with `*` (any run of characters) or `?` (one character): `light.*`, `sensor.*_power`. _Avoid_: wildcard, glob (in texts).

**Rate limit** — At most one state change of an entity per *Seconds between messages*: the first at once, those inside the time merged into the latest, which is sent when the time is up. Per entity, for state changes only. _Avoid_: throttle, debounce.

**Repeat** — A frame that carries the very change an entity's last accepted frame did (same time stamp): not sent. Home Assistant does not replay changes after a reconnect, so a repeat is what a proxy or a restart could cause. _Avoid_: duplicate.

**State change** — An entity's state (and attributes) became another: Home Assistant's `state_changed` event, as a Modcron message with the new and the previous state. _Avoid_: update.

**Template** — A Jinja text Home Assistant renders (`{{ states('sensor.temp') }}`). Not a Modcron `{{path}}`: Modcron never fills anything into it. _Avoid_: expression, formula.
