import com.tencent.tinker.build.patch.Configuration;
import com.tencent.tinker.build.patch.Runner;
import com.tencent.tinker.build.util.Logger;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.HexFormat;

public final class ReaderPatch extends Runner {
    private ReaderPatch() { super(true); }

    public static void main(String[] args) throws Exception {
        if (args.length != 4 || !args[2].matches("[a-zA-Z0-9_.-]{1,128}")) {
            throw new IllegalArgumentException("Expected baseline.apk candidate.apk TINKER_ID new-output-directory");
        }
        Path base = Path.of(args[0]).toRealPath();
        Path candidate = Path.of(args[1]).toRealPath();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new DigestInputStream(Files.newInputStream(base), digest)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        // The patch builder owns its output tree. Never point it at an existing archive.
        Path output = Files.createDirectory(Path.of(args[3]).toAbsolutePath());
        Path xml = Files.createTempFile("kai-tinker-", ".xml");
        try {
            Files.writeString(xml, """
                <tinkerPatch>
                  <issue id="property">
                    <useSign value="false"/><ignoreWarning value="false"/>
                    <allowLoaderInAnyDex value="true"/><removeLoaderForAllDex value="true"/>
                  </issue>
                  <issue id="dex"><dexMode value="raw"/><pattern value="classes*.dex"/>
                    <loader value="com.tencent.tinker.loader.*"/><loader value="io.github.kai.reader.ReaderApplication"/>
                  </issue>
                  <issue id="packageConfig">
                    <configField name="TINKER_ID" value="%s"/>
                    <configField name="BASE_APK_SHA256" value="%s"/>
                  </issue>
                </tinkerPatch>
                """.formatted(args[2], HexFormat.of().formatHex(digest.digest())));
            ReaderPatch runner = new ReaderPatch();
            runner.mConfig = new Configuration(xml.toFile(), output.toFile(), base.toFile(), candidate.toFile());
            Logger.initLogger(runner.mConfig);
            runner.tinkerPatch();
        } finally {
            Logger.closeLogger();
            Files.deleteIfExists(xml);
        }
    }
}
