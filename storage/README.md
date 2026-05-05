# File Storage Service

Java service (run as 4 containers: s1, s2, s3, s4). Each container:

- Stores encrypted file chunks (AES)
- Locks files during upload, download, delete
- Exposes `GET /health`
- Uses its own Docker volume

**Base image:** `pedrombmachado/ntu_lubuntu:comp20081`

To be implemented.
