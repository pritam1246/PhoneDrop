#!/bin/bash
# Double-click this file in Finder to start PhoneDrop.
cd "$(dirname "$0")"
( sleep 1; open "http://localhost:${PHONEDROP_PORT:-8765}" ) &
exec python3 server.py

