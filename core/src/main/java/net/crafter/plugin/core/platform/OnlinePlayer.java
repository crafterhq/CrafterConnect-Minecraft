package net.crafter.plugin.core.platform;

import java.util.UUID;

/** A player online right now (protocol 3 player events, snapshots and requests) */
public record OnlinePlayer(UUID uuid, String name) {}
