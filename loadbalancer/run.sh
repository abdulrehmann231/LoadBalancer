#!/bin/sh
set -eu

PORT="${PORT:-8080}"
CP="/app:mysql-connector-j.jar"
if [ -f /app/mysql-connector-j.jar ]; then
  CP="/app:/app/mysql-connector-j.jar"
fi

cd /app

# Compile (with MySQL connector for DbAclStore, ChunkStore; ChunkedService for chunking)
javac -cp "$CP" ChunkStore.java ChunkedService.java DbAclStore.java LoadBalancer.java

# Run (ACLs stored in MySQL when MYSQL_HOST is set)
exec java -cp "$CP" LoadBalancer "${PORT}"

