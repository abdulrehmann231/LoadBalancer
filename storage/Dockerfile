# Storage service (HTTP file/folder API) using Java 21
FROM pedrombmachado/ntu_lubuntu:comp20081

WORKDIR /app

RUN apt-get update && apt-get install -y wget gnupg lsb-release ca-certificates && \
    wget -O - https://packages.adoptium.net/artifactory/api/gpg/key/public | gpg --dearmor -o /usr/share/keyrings/adoptium.gpg && \
    echo "deb [signed-by=/usr/share/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb $(lsb_release -sc) main" | tee /etc/apt/sources.list.d/adoptium.list && \
    apt-get update && apt-get install -y temurin-21-jdk && \
    apt-get clean && rm -rf /var/lib/apt/lists/*

COPY src/StorageService.java /app/StorageService.java
COPY run.sh /app/run.sh
RUN chmod +x /app/run.sh

EXPOSE 8080

ENV DATA_DIR=/data
VOLUME /data

CMD ["sh", "/app/run.sh"]
