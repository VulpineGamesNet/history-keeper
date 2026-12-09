import com.vulpine.historykeeper.cmd.Inspector;

import java.nio.charset.StandardCharsets;
import java.util.zip.ZipFile;

/**
 * Two things the inspector depends on that nothing else would catch. No test framework, no new deps.
 *
 * Run after ./gradlew build:
 *   MC=build/moddev/artifacts/neoforge-21.1.248-merged.jar
 *   CP=build/classes/java/main:$MC:$(paste -sd: build/moddev/serverLegacyClasspath.txt)
 *   javac -cp $CP -d /tmp/hkchk tools/InspectorCheck.java
 *   java  -cp $CP:/tmp/hkchk InspectorCheck $MC
 * (Inspector references chat components, so the JVM needs Minecraft and its libraries to verify it.)
 *
 * 1. CSV export: detail holds player-typed chat, so quoting and formula defusing must hold.
 * 2. The spam refund reads a private vanilla field by name. A moderator was "Kicked for spamming"
 *    while clicking [Next]; if a Minecraft bump renames the field the refund silently turns off,
 *    and this is where that shows up before a player finds it.
 */
public class InspectorCheck {

    static int checks = 0;
    static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + what);
        System.out.println("  ok: " + what);
    }

    public static void main(String[] args) throws Exception {
        check(Inspector.csv(null).isEmpty() && Inspector.csv("").isEmpty(), "null and empty become an empty field");
        check(Inspector.csv("minecraft:stone").equals("minecraft:stone"), "plain text is untouched");
        check(Inspector.csv("a,b").equals("\"a,b\""), "comma is quoted");
        check(Inspector.csv("say \"hi\"").equals("\"say \"\"hi\"\"\""), "quotes are doubled");
        check(Inspector.csv("line1\nline2").equals("\"line1\nline2\""), "newline is quoted");
        check(Inspector.csv("=HYPERLINK(\"http://x\",\"y\")").startsWith("\"'="), "formula is defused, then quoted");
        check(Inspector.csv("@SUM(A1)").equals("'@SUM(A1)") && Inspector.csv("+1").equals("'+1")
                && Inspector.csv("-1").equals("'-1"), "leading @ + - are defused");
        check(Inspector.csv("/tp @p").equals("/tp @p"), "a logged command is left alone");

        // Loading the class would need all of NeoForge on the classpath; its constant pool is enough.
        try (ZipFile mc = new ZipFile(args[0])) {
            byte[] cls = mc.getInputStream(mc.getEntry(
                    "net/minecraft/server/network/ServerGamePacketListenerImpl.class")).readAllBytes();
            check(new String(cls, StandardCharsets.ISO_8859_1).contains("chatSpamTickCount"),
                    "ServerGamePacketListenerImpl still has chatSpamTickCount");
        }

        System.out.println(checks + " checks passed");
    }
}
