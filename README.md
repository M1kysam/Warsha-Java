# Warsha

Warsha is a local Java application for a car repair workshop. The front desk creates a ticket before work starts, tracks the job, shares approval links for extra work and records payments. The owner can review workload and collections, manage accounts, handle the notification outbox and make backups.

## Start

Install Java 21 or newer. Extract the archive and open a terminal in the Warsha folder. The archive includes the runnable JAR and source.

```sh
java -jar warsha.jar
```

Open **http://127.0.0.1:8080** and create the first owner account. There are no default credentials. If port 8080 is already in use, run `java -jar warsha.jar --web data 8090` and open **http://127.0.0.1:8090**.

For the Scanner menu, stop the browser server with Ctrl+C, then run `java -jar warsha.jar --cli`. Both modes use the same data folder and only one process can open it at a time. Terminal mode supports staff operations. Use browser mode for photos and the customer approval page.

To rebuild on Windows with a JDK, run `powershell -ExecutionPolicy Bypass -File .\build.ps1`. On macOS or Linux:

```sh
mkdir -p build/classes
javac --release 21 -encoding UTF-8 -d build/classes src/warsha/*.java
jar --create --file warsha.jar --main-class warsha.Main -C build/classes . web
```

## Walk through a job

1. Set up an owner account. Use **Staff accounts** to create a desk user and demonstrate the two roles.
2. Enter a vehicle plate, a sample customer and phone, the requested service, a future ready time, and an estimate. Upload a JPEG, PNG or WebP up to 1 MiB if useful.
3. Start work from the ticket. Move it to **Blocked** with a reason if it cannot proceed. An owner can override a transition with a reason, which the system records in the audit log.
4. Create a quote for extra work and copy the approval URL. Open it in a private browser window on the same computer and approve or decline. Refresh the workshop ticket to see the decision. A pending quote prevents release, and approval increases the amount due.
5. Record a partial or full payment. A closed ticket can still carry a balance. Check the owner summary and audit log.
6. In the outbox, mark a pending WhatsApp item **Failed** to create its SMS fallback. Use **Simulated** to demonstrate processing. **Sent** records a manual delivery.
7. Create an owner backup. Warsha shows its local path under `data/backups`.

## Implementation

| Component | Behavior |
| --- | --- |
| Java domain | State transitions, integer piastres, duplicate payment reference checks, 48-hour approval tokens, and overdue alerts |
| Persistence | Atomic snapshots for committed ticket changes, a process lock, and version checks to reject stale updates |
| Login | Salted PBKDF2 password hashes, expiring sessions, generic failures, role checks, and a 10-minute lockout after five failed attempts per username |
| Browser API | Localhost binding, origin and CSRF checks, bounded JSON parsing and uploads, and authenticated photo access |
| Coursework | The Scanner menu demonstrates variables, validation, selection, loops, and methods. The JSON parser uses depth-limited recursion. |

Data stays on the computer and workshop operations can continue without internet. The mobile layout can be demonstrated by resizing the browser. The included server listens on localhost, so customer links are demonstrated on the same computer. Live messaging and payment processing require separate provider integrations and a reachable HTTPS deployment. InstaPay and wallet entries in this build record payments made outside Warsha. Inventory, suppliers, technician pay and fleet accounts remain phase two.

Accounts, tickets and photos are stored under `data`. Lockout counters and active sessions are held in memory and reset on restart. Protect the data folder and backup archives with OS access controls. For a restore, stop Warsha and extract a backup into a **new empty folder**, then launch it with `java -jar warsha.jar --web restored-data 8080` using the actual restored folder name. The archive contains the account file, workshop data and photos.

Before presenting, add your name and student ID, the workshop details, your interview findings, and a verified customer quote to the PowerPoint.
