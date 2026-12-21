# 18 · Print files for Xerox orders (system design)

A student ordering a Xerox can attach the PDFs to print. Their assigned agent opens them during the delivery.

## 1. Requirements and limits

| Limit | Value | Where it is enforced |
|---|---|---|
| Files per order | 5 | app, `POST /v1/requests` |
| Total size per order (so also per file) | 10 MiB | app, upload, `POST /v1/requests` |
| Pages per file | 999 | upload |
| Uploaded but not ordered, per student | 15 files and 30 MiB | upload |
| Uploads being parsed at once, per server | 4 | upload |
| Rate limits per student per minute | 15 uploads, 30 removals, 30 downloads | rate limit filter |

The app reads the first two from `GET /v1/campus/locations` (`printPdfMaxFiles`, `printPdfMaxTotalBytes`).
Both are absent when storage is off, and an older server doesn't send them, so the app then hides the feature
instead of sending files that would be ignored.

## 2. Flow

```
 app                                API                         PostgreSQL        B2 (private)
  | pick PDFs, keep private copies   |                              |                  |
  | PUT /v1/print-uploads/{id} ----> | size, parse, safety checks   |                  |
  |   (one file at a time)           | reserve row (expires 1 h) -> |                  |
  |                                  | lock student, check quota    |                  |
  |                                  | store object ----------------------------------> |
  | POST /v1/requests {printPdfIds}->| lock rows, check total ----> | link, expires 7 d|
  |                     agent: GET /v1/requests/{id}/print-pdfs/{fileId}               |
  |                                  | is this the assigned agent? stream ------------ |
  |                                  | job every 5 min: delete expired and finished -> |
```

* **One request per file.** A dropped connection costs one file, not all of them. The upload ID is chosen by
  the phone, so a retry is safe, and the app skips files the server already has.
* **The order is atomic.** All files are linked in the transaction that creates the order and payment record.
  Any missing, expired or over-limit file fails the whole order with nothing charged.
* **Why bytes go through the API, not a presigned URL.** Every file must be parsed on the server before an
  agent can open it, and every download must check who the agent is now. A presigned download link would keep
  working for an agent who was replaced. At 10 MiB an order and 4 parsers, one server can carry this. If
  upload traffic outgrows it, move uploads to a presigned `pending/` key with a finish call, as photos do.

## 3. Data

`print_pdf` (V20, V21): one row per file. Key `(requester_id, id)`; `request_id` (null until ordered),
`position`, `file_name`, `size_bytes`, `page_count`, `expires_at`, `retry_after`.
The object key is derived, never sent by the phone: `print-pdfs/{requester}/{id}.pdf`.

## 4. Expiry (TTL)

B2 lifecycle rules count whole days from upload and know nothing about orders, so the database owns the real
TTL and the bucket rules are only a safety net.

| State of a file | Removed from storage |
|---|---|
| Removed by the student before ordering | at once (`DELETE /v1/print-uploads/{id}`) |
| Uploaded, never ordered | 1 hour, on the next job run |
| Order delivered, cancelled, expired, refunded or disputed | next job run (every 5 minutes) |
| Order stuck unfinished | 7 days after checkout; access ends then too |
| Missed by everything above (lost database row, long outage) | bucket rule: hidden at 7 days, erased a day later |

The row is deleted only after the object is. A delete that fails is retried 15 minutes later and doesn't hold
up the others.

### Deleting on B2

B2 keeps every version. A delete that names no version only **hides** the file, which stays stored and billed.
`StorageService.delete` therefore lists the versions of the key and deletes each one, for photos and bills too.
The application key needs `listFiles` and `deleteFiles`; without listing, it falls back to hiding and the
bucket rules erase the file.

### Bucket rules (set once by hand)

`deploy/b2-lifecycle-rules.json` holds the rules for every prefix the server writes:

| Prefix | Hidden after upload | Erased after hiding | Why |
|---|---|---|---|
| `print-pdfs/` | 7 days | 1 day | backstop for the job |
| `pending/` | 1 day | 1 day | photo staging; lives minutes |
| `chats/` | 30 days | 1 day | the API stops serving a chat photo after 7 days |
| `requests/` | never | 1 day | kept as long as the database says (issue reports) |
| `bills/` | 200 days | 1 day | catches bill photos no order ever used |

In the B2 console open the bucket's **Lifecycle Settings**, choose custom rules and enter one row per prefix
Saving replaces
the bucket's current setting, including "Keep only the last version", so look at what is there first. The five
prefixes are everything the server writes, and each keeps the 1-day erase. The server never changes bucket settings itself.

## 5. Security

* Private bucket; no public or presigned link for print files.
* Parsed before storing: encrypted files, scripts, launch actions, forms that submit and embedded files are
  refused. This is not a virus scan.
* The requester sees files from checkout to delivery; only the currently assigned agent sees them, while the
  delivery is in progress. The open feed shows no file names.
* Phones keep private temporary copies, cleared on logout. A copy the agent saves is theirs to manage.

## 6. Rollout

0. Keep the bucket private with encryption at rest on, and allow 10 MiB bodies on the upload route at the API edge.
1. Deploy the backend (Flyway V21), then the app. An app built for the single-file API no longer sees
   `printPdfEnabled`, so it hides the attach button until it is updated.
2. Set the bucket rules and check the application key's capabilities.
3. Watch upload latency, `PRINT_PDF_BUSY` and `PRINT_PDF_QUOTA` counts, and the `print-pdf-retention` job log.

Later, if needed: resumable uploads, virus scanning in a sandbox, and per-file print options (copies, colour).
