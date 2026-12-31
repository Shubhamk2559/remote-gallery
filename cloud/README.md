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

## Storage
Without `S3_BUCKET`, finished media stays in `DATA_DIR` (development only). For any S3-compatible bucket (path-style URLs) set:

`S3_ENDPOINT`, `S3_BUCKET`, `S3_REGION` (default `auto`), `S3_ACCESS_KEY_ID`, `S3_SECRET_ACCESS_KEY`

Keep the bucket private; downloads go through this API so that access is checked on every request. `DATA_DIR` still holds the database and partial uploads, so it must be persistent and backed up. A single object is limited by the provider's single-PUT maximum (usually 5 GB). Failed deletions are retried every minute.

## Encryption
The server stores whatever bytes it receives. `CloudCrypto.kt` and `CloudApi.kt` in the app implement encryption and upload, but the app screens do not call them yet. `POST /join` and `/groups` accept an optional `boxkey`; `PUT /grants/:viewer` accepts `{"key": "<wrapped gallery key>"}`; `GET /me` returns `pubkey`, `boxkey` and `wrapped`.

A member can leave with `DELETE /devices/<own id>`. Behind a proxy the rate limit is shared by all clients.
