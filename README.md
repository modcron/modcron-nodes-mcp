# Modcron MCP nodes

**Beta.** Needs a Modcron server with Node API 0.26 or later. Both directions: flows as tools for agents (the
**MCP endpoint** service, **MCP Tool** and **MCP Error**), other MCP servers' tools in a flow (**MCP Call** and
the **MCP server** service), and both at once: other servers' tools offered on your own endpoint, with a flow in
between (**MCP Bridge**).

Flows as tools for AI agents, and other MCP servers' tools in flows. An agent that speaks the
[Model Context Protocol](https://modelcontextprotocol.io) (MCP) connects to an endpoint on Modcron's flows port, sees
a list of tools, and calls them; each tool is a flow. The other way round, MCP Call calls a tool of any MCP server
from a flow.

## Flows as tools

- **MCP endpoint** (a service): the path agents connect to (such as `/mcp/home`), the name and description
  they see, the key they must present, the web pages allowed to call it, and how many calls a minute it takes
  (60 by default). Its tools are the MCP Tool nodes that name it, while they are deployed and enabled.
- **MCP Tool** (a trigger, one per tool): the tool's name, the description the AI model reads, its inputs
  (name, type, required, description) and how long the agent waits. Each call becomes one message whose
  payload is the arguments; the message that reaches the node's reply connector is the tool's result.
- **MCP Error**: turns a failed message into a tool error the agent can read.

The usual flow: **MCP Tool → your nodes → the MCP Tool's reply connector**, with every error output going
through one MCP Error on its way back to the reply connector.

## What the agent gets

| The reply's payload | The tool result |
|---|---|
| already a tool result: `{"content": [{"type": "text", "text": "..."}]}` | as it is |
| text | one text block |
| a JSON object | its JSON as text, and the object as structured content |
| any other JSON | its JSON as text |

A reply whose `payload.isError` is `true` (the path can be changed) is a tool error. With no reply within the
wait time the agent is told, in words, that the tool did not answer in time. A call whose arguments do not fit
the inputs (a required one missing, a wrong type, one not listed) is refused in words and never reaches the flow.

## Connecting an agent

Give the agent the endpoint's address, such as `http://<host>:8081/hooks/<namespace id>/mcp/home`, and the
header `Authorization: Bearer <key>`. The endpoint speaks MCP over streamable HTTP: the stateless revision
(2026-07-28) and the earlier ones that open with `initialize` (2025-11-25 back to 2024-11-05). It keeps no
sessions and sends no change notifications: agents read the tool list again when they need it, and a tool
switched off or removed leaves the list at once.

A request with an `Origin` header (from a web page in a browser) is refused unless that origin is listed in the
endpoint's allowed origins.

## Calling other MCP servers' tools

- **MCP server** (a service): the server's address (streamable HTTP; **HTTP only, not stdio**: most servers you find first are started as a program and talk stdio, so start such a server in its HTTP mode, or put an HTTP gateway in front of it; for the reference servers, `npx @modelcontextprotocol/server-everything streamableHttp`, and `npx @modelcontextprotocol/server-filesystem --transport streamable-http <folder>`; then give the service the address it prints), its key (sent as `Authorization: Bearer <key>`,
  or in a header you name) and the protocol: `auto` asks the server (`server/discover`) and uses the stateless
  revision when it can, else the earlier revisions that open with `initialize` (with the server's session, closed
  after each use).
- **How to sign in** (on the MCP server service): **A fixed key**, as above, or **Sign in**, for an MCP server
  that asks you to sign in at its provider (OAuth). Deploy the service, then press **Sign in** in Settings ›
  Services. Modcron finds where to sign in from the service's address (the 401 the server answers and its
  protected-resource metadata, then the provider's metadata), registers itself at the provider when you left
  the client id empty and the provider allows it, and lists the scopes the server offers: only what you tick is
  asked for. **Keep me signed in**, where the provider offers it, lets Modcron renew the sign-in by itself;
  without it you sign in again when the token ends. MCP Call then sends the sign-in's token, and not the key. A
  token the server refuses is renewed once: a request that only reads is tried once more; a tool call is not
  sent again, and the error says the tool was not run. Sign-in needs `https`, or `http` on this machine.
  For a server on plain `http` elsewhere, use a fixed key.
  If the provider's page says that it does not know the application while the service is still signed in,
  sign out of the service, then sign in again: Modcron then registers itself anew. (With a client id you
  typed in, Modcron registers nothing.)
- **MCP Call** (a node): the tool (chosen from the server's list, or typed), where the arguments are in the message
  (by default the whole payload) and how long to wait. The arguments are checked against the tool's input schema
  before anything is sent. The result becomes the payload: `content`, `text` (the text blocks joined) and
  `structuredContent` when the tool gives one. A tool error leaves by the error output with the tool's words, its
  payload marked `isError: true`. **Tool from**: `fixed` (the tool named here) or `message` (the tool an MCP Bridge
  was called for, see below). A new MCP Call waits 25 s, less than the 30 s an MCP Bridge or MCP Tool waits for
  its reply, so a slow call's words reach the agent in time; a node saved before keeps its 60 s.

A call is sent **once and never again**: when its answer is lost or late, the error says the tool may have run and
to check before calling it again. Requests that only read (`server/discover`, `initialize`, `tools/list`) are sent
again after a lost connection or a gateway error (502, 503, 504); a repeated `initialize` can leave one unused
session on the server, which servers usually end themselves. The session is closed in one try after the call; if
that fails, the result still leaves the node, and the session is left to the server. Simulate lists the server's tools and checks the arguments, but never calls the tool; it shows the call a
real run would make. An answer is read up to 10 MB, streamed answers (server-sent events) included, counted in the
server's working memory. A server with little working memory refuses a smaller one.

## Bridging other MCP servers onto your endpoint

**MCP Bridge** (a trigger) offers tools of another MCP server on one of your MCP endpoints, with a flow between
the agent and that server: to log each call, change an argument, refuse a call, or ask for an approval.

    MCP Bridge → (your nodes) → MCP Call (Tool from: message) → the MCP Bridge's reply connector
                                MCP Call's error output → MCP Error → the reply connector

Wired straight to MCP Call and back, the bridge passes everything through: the agent gets the remote tool's
result as it is (text, images, audio, resource links, structured content) and its tool errors in the remote
server's own words. A message that reaches the reply connector from an error output (MCP Call could not reach the
server, a node refused) is a tool error in that error's words, unless a node after the failure made an answer:
a text, or a tool result (`{"content": [...]}`), is sent as the answer, so a flow may answer for a failed call
("the last known price is …").

- **Settings:** the endpoint, the MCP server, the **tools to offer** (ticked from the server's list; **none is
  offered until ticked**; a tool that does not say it only reads is marked *changes things* in the list), a
  **name prefix** (agents call `get_quote` as `broker_get_quote`; the remote server gets its own name), the wait
  (30 s by default, the flows listener's own) and how often the list is read again (every 5 minutes by default).
- **What agents see:** each ticked tool under the prefix, with the remote server's own description, title,
  input and output schemas, icons and hints (`readOnlyHint`, `destructiveHint`, `idempotentHint`,
  `openWorldHint`), passed on unchanged. The hints are the remote server's claims, not checked here; a node in
  between can make an output schema untrue.
- **One call is one message.** The payload is the agent's arguments, already checked against the remote tool's
  input schema (a call that does not fit is refused in words and the flow never sees it). The message's
  **tags** say which tool; they are the bridge's contract, so route on them:
  - `mcp-tool:<name>`: the tool's name on the remote server, without the prefix (what MCP Call calls);
  - `mcp-name:<name>`: the name the agent called, with the prefix;
  - `mcp-server:<service>`: the MCP server service the tool is from.
- **Several bridges on one endpoint** are the usual case: one per server, each with its own prefix, beside your
  own MCP Tools. A tool name offered twice on one endpoint (two bridges without a prefix, or a bridge tool named as
  an MCP Tool) is refused before deploy, by both nodes.
- **When the list is read:** at start, then every few minutes. A tool changed on the server is offered changed
  from the next read; a ticked tool the server no longer lists leaves the list, the node's alarm names it, and an
  agent calling it from an older list is told in words. A tool new on the server is not offered until ticked.
  While the server cannot be reached or refuses the key, the agents get the last list read (kept for a restart,
  in the plugin's data folder) and the alarm says why; a call then goes to the flow, and MCP Call's words reach
  the agent. Before any list was read, nothing is offered.
  To see changes sooner, set **Read the tools every** lower (1 minute at the least). The bridge does not hear a
  server's `notifications/tools/list_changed`: it holds no open connection to the server (each read is a few
  short requests, or a session closed right after them), so there is nothing such a notice could arrive on; the
  next read finds the change. A deploy of the bridge's flow, a reset and a server start read the list at once;
  an enable reads it within a minute.
- **Limits:** the endpoint's calls a minute count bridge calls too; the remote server's own limits come back as
  MCP Call's words (a call is sent once, never again); the wait: give the MCP Call a shorter wait than the bridge
  (the draft check warns when it is not). A new MCP Call in the editor waits 25 s; one written in a flow by
  hand or through the Server API without a wait time waits 60 s, so give it one there.
- **What it does not do:** resources, prompts, sampling, elicitation, completion, progress, tasks and list-change
  notifications are not bridged (only tools); the remote server's instructions are not passed on; stdio servers
  as for MCP Call.

### What it was tried against

In automated tests and on a local Modcron server, not against any real MCP server or agent in use:

- **Sign in:** the plugin's side only (the token sent, a refused token renewed once, a service that needs
  signing in sending nothing, a fixed key unchanged), against this plugin's own endpoint code. Finding the
  provider and the sign-in itself are the server's.
- **MCP Call** against the official MCP Java SDK 2.2.0's test servers (its stateless server of the 2026-07-28
  revision, and its server that opens with `initialize`, which settles on 2025-11-25), and against this plugin's
  own endpoint code (both kinds).
- **The endpoint** against the same SDK's clients of both kinds, in tests and on a local Modcron server (128 MB
  heap, also on one CPU): tools listed and called through flows, tool errors through MCP Error, a wrong key,
  tools switched off and on, a redeploy.

- **MCP Bridge** against a stand-in server with a fixed key built on the same SDK (both kinds), with the SDK's
  stateless client as the agent: three bridges and an MCP Tool on one endpoint, a node between that changes an
  argument and one that refuses, the server down and refusing the key, a tool removed and one changed.

So the revisions exercised are 2026-07-28 and 2025-11-25. The earlier ones (2025-06-18, 2025-03-26, 2024-11-05)
are written from the specification and not tried.

## Build

Needs Java 26 or newer and Maven, with the Modcron Node API in the local Maven repository.

```
mvn verify
```

The tests call the endpoint with the official MCP Java SDK's clients (both the stateless and the `initialize`
kind), call the SDK's servers of both kinds with MCP Call, and run two endpoints at once with 512 MB of memory
for Java and a burst of everyday calls. `mvn test -Pbelow-floor` runs bursts of megabyte calls with 128 MB of
memory for Java, which is best effort.

## Licence

Apache License 2.0; see [LICENSE](LICENSE) and [NOTICE](NOTICE).
