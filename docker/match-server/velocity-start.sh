#!/bin/bash
set -e
cd /velocity

if ! command -v jq &> /dev/null; then
    apt-get update -qq && apt-get install -y -qq jq curl
fi

if [ ! -f velocity.jar ]; then
    echo "Downloading Velocity 3.4.0..."
    URL=$(curl -fsSL "https://fill.papermc.io/v3/projects/velocity/versions/3.4.0/builds" | jq -r 'first(.[] | select(.channel == "STABLE" or .channel == "recommended")) | .downloads["server:default"].url')
    echo "Downloading from: $URL"
    curl -fsSL -o velocity.jar "$URL"
fi

exec java -Xms512M -Xmx512M -XX:+UseG1GC -jar velocity.jar
