# Use the module container: desktop + JavaFX. You run the container,
# see the Linux desktop (RDP on port 3389), and launch the JavaFX app inside it.
FROM pedrombmachado/ntu_lubuntu:comp20081

# Put the app under the desktop user home, e.g. /home/ntu-user/app
WORKDIR /home/ntu-user/app
RUN mkdir -p /home/ntu-user/app/data && \
    # Make sure the desktop user can write the SQLite DB and salt into the data directory
    chown -R ntu-user:ntu-user /home/ntu-user/app && \
    chmod -R 775 /home/ntu-user/app

# Ensure JRE 20+ (Java 21) for running the executable JAR
RUN apt-get update && apt-get install -y wget gnupg lsb-release ca-certificates && \
    wget -O - https://packages.adoptium.net/artifactory/api/gpg/key/public | gpg --dearmor -o /usr/share/keyrings/adoptium.gpg && \
    echo "deb [signed-by=/usr/share/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb $(lsb_release -sc) main" | tee /etc/apt/sources.list.d/adoptium.list && \
    apt-get update && apt-get install -y temurin-21-jdk && \
    apt-get clean && rm -rf /var/lib/apt/lists/* && \
    update-alternatives --set java /usr/lib/jvm/temurin-21-jdk-amd64/bin/java 2>/dev/null || true

# Copy the shaded JAR into the app directory under the desktop user
COPY JavaFXApplication1/target/JavaFXApplication1-1.0-SNAPSHOT-shaded.jar app.jar

# Optional launcher script: run the JavaFX app from the desktop (terminal or shortcut).
# You can still run `java -jar app.jar` directly; the app itself chooses a data directory
# next to the JAR (./data) when SQLITE_DB_PATH is not set.
RUN echo '#!/bin/sh\nexport SQLITE_DB_PATH="${SQLITE_DB_PATH:-/home/ntu-user/app/data/comp20081.db}"\nexec java -jar /home/ntu-user/app/app.jar' > /home/ntu-user/app/run-app.sh && chmod +x /home/ntu-user/app/run-app.sh

# Do NOT override CMD/ENTRYPOINT: use the base image's default so the desktop (RDP) starts.
# The local SQLite DB and salt live under /home/ntu-user/app/data (backed by the sqlite_data volume).
