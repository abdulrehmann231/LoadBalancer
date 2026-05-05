# COMP20081 Coursework Checklist

Status: **Done** ✅ | **Partial** ⚠️ | **Not done** ❌

---

## Infrastructure & Docker

| Requirement | Status | Notes |
|------------|--------|--------|
| Use `pedrombmachado/ntu_lubuntu:comp20081` | ✅ | All relevant services use this image. |
| Use Docker Compose | ✅ | `docker-compose.yml` present. |
| Load balancer in its own container | ✅ | `loadbalancer` service; currently `sleep infinity` — **logic to implement**. |
| 4 file storage containers | ✅ | `storage1`–`storage4` with separate volumes. |
| MySQL in its own container | ✅ | `mysql` on port 3307. |
| GUI + SQLite in one container | ✅ | `gui` service: RDP (3390→3389), SQLite in `/app/data`. |
| Live demo works in Docker | ✅ | You confirmed RDP and GUI work. |

---

## Build & Tech Stack

| Requirement | Status | Notes |
|------------|--------|--------|
| Executable JAR (JRE 20+) | ✅ | `pom.xml`: Java **21** (source/target/release); JavaFX 21; gui Dockerfile installs **Temurin 21** (JRE 20+). Rebuild JAR and gui image to use. |
| Project builds with Maven in NetBeans | ✅ | Maven POM, shade/jar plugins; NetBeans-compatible. |
| JavaFX + Scene Builder (no Swing) | ✅ | JavaFX + FXML (Scene Builder); no Swing in codebase. |

---

## Load Balancer

| Requirement | Status | Notes |
|------------|--------|--------|
| At least 3 load-balancing algorithms | ❌ | `loadbalancer` is placeholder (`sleep infinity`). Need e.g. Round Robin, FCFS, Priority/SJN (per loadbalancer README). |
| Requests distributed across storage containers | ❌ | To implement in load balancer. |
| Health checks for storage containers | ❌ | Load balancer README mentions `GET /health`; not implemented. |
| Artificial delay (30–90 s) | ❌ | To implement in load balancer. |

---

## Storage & Files

| Requirement | Status | Notes |
|------------|--------|--------|
| File chunking implemented | ❌ | MySQL schema has `chunk_placement` / `file_metadata`; no app logic for chunking yet. |
| File locking during operations | ❌ | Storage README mentions it; not implemented. |
| File upload, download, delete, share | ❌ | GUI has login/register + user list only; no file operations. |
| ACLs (read/write) | ⚠️ | MySQL has `acls` table; no GUI or backend logic using it yet. |

---

## Data & Auth

| Requirement | Status | Notes |
|------------|--------|--------|
| SQLite for local/session data | ✅ | GUI uses SQLite (`DB.java`, `SQLITE_DB_PATH`); table `Users` (name, password). |
| MySQL for users, files, ACLs | ⚠️ | Schema in `mysql/init/01-schema.sql` (users, file_metadata, chunk_placement, acls, logs). **App uses only SQLite**; no MySQL driver or code. |
| Sync between SQLite and MySQL | ❌ | No sync logic; GUI talks only to SQLite. |
| AES encryption for passwords/files | ⚠️ | Passwords: **PBKDF2** in `DB.java`, not AES. Checklist says "AES encryption for passwords/files" — confirm if AES is required or PBKDF2 is acceptable for passwords; file encryption (AES) not present. |
| User authentication (Admin / Standard) | ⚠️ | Login/register present. MySQL schema has `users.role`; SQLite table has no role. No Admin vs Standard enforcement in GUI. |

---

## Features

| Requirement | Status | Notes |
|------------|--------|--------|
| Terminal commands (ls, cp, mv, mkdir, etc.) | ❌ | Not in GUI. |
| Logging of all actions/events | ⚠️ | MySQL `logs` table exists; `DB.log()` is simple print. No structured logging to DB or file. |
| Performance metrics | ❌ | Not implemented. |

---

## Submission & Presentation

| Requirement | Status | Notes |
|------------|--------|--------|
| Private Git repo on Olympus | ❓ | You need to create/use repo at https://olympus.ntu.ac.uk. |
| 6-slide presentation (template) | ❓ | Use course template; not in this repo. |

---

## Summary: Priority Gaps

1. **JRE 20+** — Bump `pom.xml` to Java 20 (or 21) and ensure JAR runs on JRE 20+; update gui Dockerfile if needed.
2. **Load balancer** — Implement service with ≥3 algorithms, health checks, 30–90 s delay, and distribution across storage.
3. **Storage services** — Implement HTTP APIs (e.g. chunks, health), AES for files, file locking.
4. **GUI** — Add file upload/download/delete/share, terminal emulation (ls, cp, mv, mkdir), Admin/Standard roles, and use MySQL (or sync SQLite↔MySQL).
5. **Sync & MySQL** — Add MySQL driver; use MySQL for users/files/ACLs and/or sync with SQLite.
6. **AES** — Clarify requirement; add AES for file encryption (and passwords if required).
7. **Logging & metrics** — Log actions/events (e.g. to MySQL `logs`); add performance metrics.

Use this checklist to track progress and submission items.
