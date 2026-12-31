# Cloud API (Node 22.13+, no dependencies)
`SETUP_SECRET=<16+ random characters> DATA_DIR=/persistent/path node server.js` behind HTTPS. Test: `node --test`.
Optional: `QUOTA_BYTES` (per group, default 5 GB), `PORT`. `schema.sql` is applied on start.

Every request is signed with the device's P-256 key: headers `x-device`, `x-time` (ms), `x-nonce`, `x-sig` (base64 DER) over `METHOD\nURL\ntime\nnonce\nsha256(body)`.

| Route | Use |
|---|---|
| POST /groups (`x-setup`), POST /join | create group, request to join |
| GET /me | dashboard data |
| POST or DELETE /devices/:id, POST /invite | owner: approve, remove, rotate invite |
| PUT or DELETE /grants/:viewer | share or unshare your own gallery |
| PUT /media/:key/:thumb or orig, then PATCH ?offset= (max 4 MB) | resumable upload |
| GET /media?device=&after= | cursor paging, includes deletions |
| GET /media/:key/:part?device= | download, supports Range |
| DELETE /media/:key, DELETE /media | delete one; delete all and stop sharing |

Limits: media is stored on local disk (not object storage), so free hosts with temporary disks will lose it. The server stores whatever bytes it receives: end-to-end encryption must be done by the app, which is not written yet. Behind a proxy the rate limit is shared by all clients.
