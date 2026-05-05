# Minimal Load Balancer service (HTTP) using Java 21; uses MySQL for persistent ACLs
FROM pedrombmachado/ntu_lubuntu:comp20081

WORKDIR /app

# Install Java runtime
RUN apt-get update && apt-get install -y wget gnupg lsb-release ca-certificates && \
    wget -O - https://packages.adoptium.net/artifactory/api/gpg/key/public | gpg --dearmor -o /usr/share/keyrings/adoptium.gpg && \
    echo "deb [signed-by=/usr/share/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb $(lsb_release -sc) main" | tee /etc/apt/sources.list.d/adoptium.list && \
    apt-get update && apt-get install -y temurin-21-jdk && \
    apt-get clean && rm -rf /var/lib/apt/lists/*

# MySQL Connector/J for persistent path_acls
RUN wget -q -O /app/mysql-connector-j.jar https://repo1.maven.org/maven2/com/mysql/mysql-connector-j/8.0.33/mysql-connector-j-8.0.33.jar

COPY src/LoadBalancer.java /app/LoadBalancer.java
COPY src/DbAclStore.java /app/DbAclStore.java
COPY src/ChunkStore.java /app/ChunkStore.java
COPY src/ChunkedService.java /app/ChunkedService.java
COPY run.sh /app/run.sh

RUN chmod +x /app/run.sh

EXPOSE 8080

CMD ["/app/run.sh"]

