package net.crafter.plugin.core;

import com.google.gson.Gson;
import net.crafter.plugin.core.model.PlayerIdentity;
import net.crafter.plugin.core.support.Fakes;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Identity reported for native Bedrock platforms (Nukkit): minecraft_bedrock plus an optional XUID */
class BedrockIdentityTest {

    private static final UUID ID = UUID.fromString("00000000-0000-0000-0009-01f3a2b4c5d6");

    @Test
    void javaPlatformsKeepTheJavaIdentityWithoutXuid() {
        CrafterConnectService service = new CrafterConnectService(new Fakes.FakePlatform());
        PlayerIdentity id = service.identityOf("Notch", ID);
        assertEquals(PlayerIdentity.MINECRAFT_JAVA, id.getType());
        assertEquals("Notch", id.getValue());
        assertNull(id.getXuid());
        assertFalse(new Gson().toJson(id).contains("xuid"), "no xuid field leaks into Java payloads");
    }

    @Test
    void nativeBedrockPlatformReportsBedrockIdentityWithXuid() {
        Fakes.FakePlatform platform = new Fakes.FakePlatform() {
            @Override public boolean nativeBedrock() { return true; }
            @Override public String xuidOf(UUID uuid) { return ID.equals(uuid) ? "2535428012345678" : null; }
        };
        CrafterConnectService service = new CrafterConnectService(platform);
        PlayerIdentity id = service.identityOf("Cool Gamer", ID);
        assertEquals(PlayerIdentity.MINECRAFT_BEDROCK, id.getType());
        assertEquals("Cool Gamer", id.getValue());
        assertEquals("2535428012345678", id.getXuid());
        assertNull(service.identityOf("Cool Gamer", UUID.randomUUID()).getXuid());
    }

    @Test
    void blankXuidIsTreatedAsMissing() {
        assertNull(new PlayerIdentity(PlayerIdentity.MINECRAFT_BEDROCK, "x", " ").getXuid());
    }
}
