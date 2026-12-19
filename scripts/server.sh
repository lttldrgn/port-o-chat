#!/bin/sh
java -Djava.util.logging.config.file=logging.properties -cp Port-O-Chat-1.0-all.jar com.lttldrgn.portochat.server.ServerLauncher "$@"
