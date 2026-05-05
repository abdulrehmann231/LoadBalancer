# comp20081_lab12

COMP20081 cloud coursework: JavaFX desktop client, HTTP load balancer, multiple storage nodes, and MySQL for shared metadata (users, ACLs, logs).

---

## Features

### Desktop application (JavaFX)

- **Login and registration** — Users are stored locally in **SQLite** with PBKDF2 password hashing; the same user records are **mirrored to MySQL** when the database is reachable so the backend can authenticate and enforce permissions consistently.
- **Session restore** — After a successful login, the current user and role are saved in SQLite; on the next launch the app can **resume the session** automatically.
- **Workspace with tabs**
  - **Files** — Folder tree and file list backed by the load balancer: browse, create folders/files, upload, download (including multi-select), edit text files, delete, move, copy; optional **sharing (ACLs)** and **chunk placement info** for large/chunked files; upload progress in a list.
  - **Terminal** — Lightweight command line over the same storage API: `whoami`, `cd`, `ls`, `mkdir`, `tree`, `ps`, `nano <path>`, `mv`, `cp`.
  - **Logs** — In-memory table of user actions; entries are **persisted to MySQL** (and a local file) and **reloaded** when the app starts.
  - **Metrics** — Human-readable report from the load balancer **`/metrics`** (request counts, latency, queue, per-node traffic, chunk summary, storage health).
  - **Users** — User list from SQLite; **admins** can create users, promote to `ADMIN`, delete users; any user can update their own password, admins can update any user’s password. Backend health check is available in this tab.

### Backend

- **Load balancer** (single entry HTTP API, default port **8081** on the host) — Discovers **four storage** services, **health-checks** them, queues incoming file/folder jobs, and applies a configurable **scheduling policy** (`round_robin`, `fcfs`, or `sjn`). Proxies `/files` and `/folders`, supports **chunked** large files spread across nodes (metadata in MySQL), and **`/acls`** for path-based read/write permissions tied to usernames from **`X-User` / `X-Role`** headers. Exposes **`/health`** and **`/metrics`**.
- **Storage nodes** — Four independent HTTP services; each stores data under its own volume (`DATA_DIR`). REST-style operations: list, read, write, create/delete files and folders, move/copy, plus chunk endpoints used by the load balancer.
- **MySQL** — Schema for **`users`**, **`file_metadata`**, ACLs, **`logs`**, and related tables (see `mysql/init/`). Host port **3307** maps to MySQL **3306** in the compose network.

### Support manager (placeholder)

- **`support-manager`** — Container in `docker-compose.yml` currently runs no application logic (`sleep infinity` in Compose); reserved for host/support duties if you extend it per module brief.

---

## How everything works

### Request path (normal file operations)

1. The **JavaFX** app uses **`BackendClient`** with base URL from **`BACKEND_BASE_URL`** (in Docker: `http://loadbalancer:8080`).
2. Every API call adds **`X-User`** and **`X-Role`** from **`SessionManager`** so the load balancer can enforce **ACLs** and optionally audit.
3. The **load balancer** enqueues the request, picks the next job using **`SCHEDULING_ALGORITHM`**, chooses a **healthy** storage node (round-robin across nodes), and forwards the HTTP method and body.
4. The **storage** service resolves paths under its data root and performs the filesystem operation. Responses may include **`X-Storage-Node`** so the client knows which node served the request.

### Chunked files

For eligible large uploads/downloads, the load balancer coordinates **striping chunks** across storage nodes; **metadata** (which chunk lives where) is kept in **MySQL** via the load balancer’s **`ChunkStore` / `ChunkedService`**. The GUI can query **`/files/chunk-info`** to show how a path is distributed.

### Identity and data stores

| Concern | Where it lives |
|--------|----------------|
| Local login, passwords (hashes), roles | **SQLite** (`Users` table; path from **`SQLITE_DB_PATH`** or `data/comp20081.db` next to the JAR) |
| Session username + role across restarts | **SQLite** (session table used by **`SessionManager`**) |
| Central user copy for backend / scripts | **MySQL** `users` — updated when SQLite changes (best-effort sync from **`DB`**) |
| ACLs, chunk metadata, persisted metrics snapshot | **MySQL** (from load balancer) |
| Audit / activity log | **MySQL** `logs` + local **`logs.txt`** (from **`DB.appendLog`**) |
| File bytes | **Storage node** disks (four separate volumes in Compose) |

### Environment variables (GUI container)

- **`SQLITE_DB_PATH`** — Absolute path to the SQLite file (Compose sets this under the desktop user’s app folder).
- **`BACKEND_BASE_URL`** — Load balancer base URL (`http://loadbalancer:8080` on the Compose network).
- **`MYSQL_*`** — Optional overrides for syncing users and logs to MySQL (defaults target the `mysql` service on the backend network).

### Load balancer configuration

- **`STORAGE_HOSTS`** — Comma-separated list of storage base URLs (Compose wires **storage1–storage4**).
- **`SCHEDULING_ALGORITHM`** — `round_robin`, `fcfs`, or `sjn` (see comments in **`LoadBalancer.java`**).

---

## Architecture and class diagrams

The figures below match the Mermaid sources you can regenerate or tweak in an editor; the PNGs are stored under **`docs/`** so they render on Git hosting and in the IDE.

### System architecture

![System architecture overview](docs/architecture.png)

The diagram summarises deployment and data paths. You reach the **JavaFX** client over **RDP** (host **3390**), where the JAR keeps **SQLite** for local users and session state. File and folder work goes out as **HTTP** to the **load balancer** (`BACKEND_BASE_URL`, with **`X-User`** and **`X-Role`** for ACLs). The balancer fans out to **four storage** replicas and uses **MySQL** for ACLs, chunk metadata, and related bookkeeping. Separately, the GUI uses **JDBC** to **MySQL** for **user mirroring** and **audit logs** (see the identity table in *How everything works*). Host **8081** maps to the balancer; **3307** to MySQL. **support-manager** is a placeholder in Compose until you add real logic.

### Client UML class diagram

![JavaFX client UML-style class diagram](docs/class-diagram.png)

This is the **desktop** side only: **`Main`** starts JavaFX **`App`**, then **`PrimaryController`** / **`RegisterController`** talk to **`DB`** (SQLite plus optional MySQL sync) and **`SessionManager`**. After login, **`WorkspaceController`** loads the tab FXML and owns a **`BackendClient`** instance; **`FilesTabController`**, **`TerminalTabController`**, and **`MetricsTabController`** each use their own client to call **`/files`**, **`/folders`**, **`/metrics`**, and so on. **`LogsTabController`** records UI events and persists via **`DB`**. The **Users** tab reuses **`SecondaryController`**, which combines **`DB`** for account administration with **`BackendClient`** for backend health checks. Nested types such as **`FileEntry`**, **`AclEntry`**, and **`ChunkInfo`** (shown as separate classes) are returned by **`BackendClient`** from list/ACL/chunk-info APIs.

---

## Project layout

- **`JavaFXApplication1/`** — JavaFX/Maven GUI, `BackendClient`, controllers, FXML.
- **`docker-compose.yml`** — MySQL, load balancer, storage1–4, **gui** (RDP desktop + JAR), **support-manager** placeholder.
- **`gui/Dockerfile`** — Desktop image; launch the app inside the container (see below).
- **`mysql/`** — MySQL init scripts.
- **`loadbalancer/`** — Load balancer source and Docker build.
- **`storage/`** — Storage HTTP service and Docker build.
- **`support-manager/`** — Reserved; not implemented beyond Compose.

---

## Run the system (module workflow)

You **must** use the module Docker flow: **start containers → RDP to the Linux desktop → run the JavaFX JAR inside the GUI container.**

### 1. Build and start

From this project root (after `mvn clean package` for the GUI JAR, e.g. in NetBeans):

```bash
docker-compose up --build -d
```

This starts **MySQL** (host port **3307**), **load balancer** (**8081:8080**), **storage1–4**, **support-manager**, and **gui**. The GUI image is based on **`pedrombmachado/ntu_lubuntu:comp20081`**; the desktop is reachable over **RDP** (**3390** on the host → **3389** in the container).

### 2. Connect and launch the app

1. Connect with **Remote Desktop** to **`localhost:3390`** (or `<host-ip>:3390`).
2. Log in: **`ntu-user`** / **`ntu-user`**.
3. From a terminal on the desktop: **`/app/run-app.sh`** or **`java -jar /app/app.jar`**.

The GUI container mounts **`sqlite_data`** so the SQLite file under the configured path survives restarts.

**Development:** Edit in NetBeans, build the JAR into `JavaFXApplication1/target/`, then rebuild the GUI image: `docker-compose up --build -d gui`.

---

## Run MySQL only

```bash
docker-compose up -d mysql
```

Connect from the host: host **`localhost`**, port **3307**, database **`comp20081`**, user **`app`**, password **`app`** (root: **`root`**).

---

## Base image (mandatory for Java services)

`pedrombmachado/ntu_lubuntu:comp20081`

---

