import com.vulpine.historykeeper.Config;
import java.lang.reflect.Field;
import java.nio.file.*;

/**
 * Exercises the real compiled Config parsing and matching. No test framework, no new deps.
 *
 * Run after ./gradlew build:
 *   javac -cp build/classes/java/main -d /tmp tools/ConfigCheck.java
 *   java  -cp build/classes/java/main:/tmp ConfigCheck
 *
 * It exists because listOf() once stripped every '[' in the value, not just the list's own
 * brackets, which silently turned "[JustDiresFakePlayer]" into a blacklist entry that could
 * never match the actor it was written for.
 */
public class ConfigCheck {

    static int checks = 0;
    static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + what);
        System.out.println("  ok: " + what);
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempFile("hkcfg", ".toml");
        Files.writeString(tmp, String.join("\n",
            "[storage]",
            "storage_type = \"mysql\"",
            "[logging]",
            // deliberately mixed case, to prove the lowercasing of command_blacklist survived
            "command_blacklist = [\"Login\", \"PASSWORD\"]",
            "actor_blacklist = [\"[JustDiresFakePlayer]\", \"rftools_builder\"]",
            "dimension_blacklist = [\"allthemodium:mining\"]",
            ""));

        Field f = Config.class.getDeclaredField("path");
        f.setAccessible(true);
        f.set(null, tmp);
        Config.reload();
        Config c = Config.get();

        System.out.println("actor_blacklist parsing:");
        check(c.actorBlacklist.size() == 2, "two entries parsed");
        check(c.actorBlacklist.contains("[JustDiresFakePlayer]"), "brackets survive parsing");
        check(c.actorBlacklist.contains("rftools_builder"), "plain name survives parsing");

        System.out.println("actorAllowed matching:");
        check(!c.actorAllowed("[JustDiresFakePlayer]"), "exact match is filtered");
        check(!c.actorAllowed("[justdiresfakeplayer]"), "match is case-insensitive");
        check(!c.actorAllowed("RFTools_Builder"), "case-insensitive on the plain name too");
        check(c.actorAllowed("Flowelfox"), "a real player is not filtered");
        check(c.actorAllowed("Fox"), "an unrelated name is not filtered");
        check(c.actorAllowed(null), "null actor does not blow up");
        // the substring trap this must NOT fall into
        check(c.actorAllowed("JustDiresFakePlayer"), "no substring match - bracketless name allowed");
        check(c.actorAllowed("rftools_builder2"), "no prefix match - a longer name is allowed");

        System.out.println("dimension_blacklist parsing and matching:");
        check(c.dimensionBlacklist.size() == 1, "one dimension entry parsed");
        check(!c.dimensionAllowed("allthemodium:mining"), "exact dimension match is filtered");
        check(!c.dimensionAllowed("AllTheModium:Mining"), "dimension match is case-insensitive");
        check(c.dimensionAllowed("minecraft:overworld"), "an unrelated dimension is not filtered");
        check(c.dimensionAllowed("allthemodium:mining2"), "no prefix match - a longer id is allowed");
        check(c.dimensionAllowed(null), "null dimension does not blow up");

        System.out.println("command_blacklist still lowercased at parse time:");
        check(!c.commandAllowed("/login secret"), "uppercase config entry still matches lowercase command");
        check(!c.commandAllowed("/changepassword x"), "substring match still works for commands");
        check(c.commandAllowed("/help"), "an unrelated command is allowed");

        System.out.println("defaults when the keys are absent:");
        Files.writeString(tmp, "[storage]\nstorage_type = \"sqlite\"\n");
        Config.reload();
        Config d = Config.get();
        check(d.actorBlacklist.isEmpty(), "actor_blacklist defaults to empty (opt-in)");
        check(d.dimensionBlacklist.isEmpty(), "dimension_blacklist defaults to empty (opt-in)");
        check(d.commandBlacklist.size() == 4, "command_blacklist default survives an absent key");

        Files.deleteIfExists(tmp);
        System.out.println("\nALL " + checks + " CHECKS PASSED");
    }
}
