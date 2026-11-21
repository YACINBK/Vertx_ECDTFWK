# LearnHarness HTTP compatibility inventory

Paths use Next.js notation. Brackets denote one path parameter. A parameter beginning with three dots consumes the remaining segments. Follow each handler for its input, response variants, status codes, headers and admission rules, including explicit method refusals. The additional twin read is defined in the integration contract.

| Public path | Declared methods | Source |
| --- | --- | --- |
| `/api/activity/abort` | POST | [handler](<../../learnharness/app/api/activity/abort/route.ts>) |
| `/api/activity` | GET | [handler](<../../learnharness/app/api/activity/route.ts>) |
| `/api/chat` | POST | [handler](<../../learnharness/app/api/chat/route.ts>) |
| `/api/chats/[id]/artifact-ui` | POST | [handler](<../../learnharness/app/api/chats/[id]/artifact-ui/route.ts>) |
| `/api/chats/[id]/dismiss` | POST | [handler](<../../learnharness/app/api/chats/[id]/dismiss/route.ts>) |
| `/api/chats/[id]/images/[snapshotId]` | GET | [handler](<../../learnharness/app/api/chats/[id]/images/[snapshotId]/route.ts>) |
| `/api/chats/[id]/markdown` | GET | [handler](<../../learnharness/app/api/chats/[id]/markdown/route.ts>) |
| `/api/chats/[id]` | GET, PUT, DELETE | [handler](<../../learnharness/app/api/chats/[id]/route.ts>) |
| `/api/chats/[id]/settings` | PUT | [handler](<../../learnharness/app/api/chats/[id]/settings/route.ts>) |
| `/api/chats/[id]/side-chats/[threadId]` | PATCH, GET | [handler](<../../learnharness/app/api/chats/[id]/side-chats/[threadId]/route.ts>) |
| `/api/chats/[id]/side-chats/[threadId]/stop` | POST | [handler](<../../learnharness/app/api/chats/[id]/side-chats/[threadId]/stop/route.ts>) |
| `/api/chats/[id]/side-chats` | GET, POST | [handler](<../../learnharness/app/api/chats/[id]/side-chats/route.ts>) |
| `/api/chats/[id]/steer` | POST | [handler](<../../learnharness/app/api/chats/[id]/steer/route.ts>) |
| `/api/chats/[id]/stream` | GET | [handler](<../../learnharness/app/api/chats/[id]/stream/route.ts>) |
| `/api/chats` | GET, POST | [handler](<../../learnharness/app/api/chats/route.ts>) |
| `/api/claude-code` | GET | [handler](<../../learnharness/app/api/claude-code/route.ts>) |
| `/api/custom-provider` | GET, POST, PATCH, DELETE | [handler](<../../learnharness/app/api/custom-provider/route.ts>) |
| `/api/events` | GET | [handler](<../../learnharness/app/api/events/route.ts>) |
| `/api/graph/costs` | GET | [handler](<../../learnharness/app/api/graph/costs/route.ts>) |
| `/api/graph/coverage/extract` | POST | [handler](<../../learnharness/app/api/graph/coverage/extract/route.ts>) |
| `/api/graph/import` | POST | [handler](<../../learnharness/app/api/graph/import/route.ts>) |
| `/api/graph/nodes/[id]` | DELETE | [handler](<../../learnharness/app/api/graph/nodes/[id]/route.ts>) |
| `/api/graph/positions` | PUT | [handler](<../../learnharness/app/api/graph/positions/route.ts>) |
| `/api/graph/render-settings` | GET, PUT | [handler](<../../learnharness/app/api/graph/render-settings/route.ts>) |
| `/api/graph` | GET | [handler](<../../learnharness/app/api/graph/route.ts>) |
| `/api/graph/sources` | GET, DELETE, POST | [handler](<../../learnharness/app/api/graph/sources/route.ts>) |
| `/api/graph/status` | GET | [handler](<../../learnharness/app/api/graph/status/route.ts>) |
| `/api/jobs` | GET | [handler](<../../learnharness/app/api/jobs/route.ts>) |
| `/api/keys/[id]` | PUT, DELETE | [handler](<../../learnharness/app/api/keys/[id]/route.ts>) |
| `/api/keys` | GET | [handler](<../../learnharness/app/api/keys/route.ts>) |
| `/api/models` | GET | [handler](<../../learnharness/app/api/models/route.ts>) |
| `/api/plugins/[id]/assets/[...file]` | GET | [handler](<../../learnharness/app/api/plugins/[id]/assets/[...file]/route.ts>) |
| `/api/plugins/[id]/call` | POST | [handler](<../../learnharness/app/api/plugins/[id]/call/route.ts>) |
| `/api/plugins/[id]/documents/markdown` | POST, OPTIONS, GET, HEAD, PUT, PATCH, DELETE | [handler](<../../learnharness/app/api/plugins/[id]/documents/markdown/route.ts>) |
| `/api/plugins/[id]` | PUT | [handler](<../../learnharness/app/api/plugins/[id]/route.ts>) |
| `/api/plugins` | GET, POST | [handler](<../../learnharness/app/api/plugins/route.ts>) |
| `/api/search` | GET | [handler](<../../learnharness/app/api/search/route.ts>) |
| `/api/settings/[section]` | PUT | [handler](<../../learnharness/app/api/settings/[section]/route.ts>) |
| `/api/settings/prompts/[...segment]` | PUT, DELETE | [handler](<../../learnharness/app/api/settings/prompts/[...segment]/route.ts>) |
| `/api/settings/prompts` | GET | [handler](<../../learnharness/app/api/settings/prompts/route.ts>) |
| `/api/settings` | GET | [handler](<../../learnharness/app/api/settings/route.ts>) |
| `/api/stt/token` | GET | [handler](<../../learnharness/app/api/stt/token/route.ts>) |
| `/api/subscriptions/browser` | GET, POST | [handler](<../../learnharness/app/api/subscriptions/browser/route.ts>) |
| `/api/subscriptions` | GET, POST | [handler](<../../learnharness/app/api/subscriptions/route.ts>) |
| `/api/themes/[id]` | DELETE | [handler](<../../learnharness/app/api/themes/[id]/route.ts>) |
| `/api/themes` | GET, POST | [handler](<../../learnharness/app/api/themes/route.ts>) |
