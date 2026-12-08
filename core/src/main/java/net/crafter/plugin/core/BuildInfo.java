package net.crafter.plugin.core;

import java.io.InputStream;
import java.util.Properties;

/** Plugin version (written from the Maven version at build time) */
public final class BuildInfo {

    /** WebSocket protocol 3 (#673): game-agnostic envelope, batched acks, resume, requests in both directions */
    public static final int PROTOCOL_V3 = 3;
    /** Protocol 2 (#37): legacy connections and backends without protocol 3 */
    public static final int PROTOCOL_V2 = 2;
    /** Protocol announced on connect */
    public static final int PROTOCOL_VERSION = PROTOCOL_V3;
    /** Game type of this plugin (catalog id) */
    public static final String GAME = "minecraft";

    private static final String VERSION = loadVersion();

    private BuildInfo() {}

    public static String version() {
        return VERSION;
    }

    private static String loadVersion() {
        try (InputStream in = BuildInfo.class.getResourceAsStream("/crafter-connect-build.properties")) {
            if (in != null) {
                Properties props = new Properties();
                props.load(in);
                String v = props.getProperty("version", "").trim();
                if (!v.isEmpty() && !v.startsWith("$")) return v;
            }
        } catch (Exception ignored) {
            // if the version cannot be read the default below is used
        }
        return "2.2.1";
    }
}
