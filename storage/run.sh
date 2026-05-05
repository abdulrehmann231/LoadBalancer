#!/bin/sh

# Fail fast on errors and undefined variables
set -eu

# Default port and data directory if not provided
PORT="${PORT:-8080}"
export DATA_DIR="${DATA_DIR:-/data}"

cd /app

# Compile the storage service (idempotent)
javac StorageService.java

# Run the HTTP storage service on the configured port
exec java StorageService "${PORT}"
