package dev.oreslang.launcher;

import dev.oreslang.nodes.ListGuestRoot;
import dev.oreslang.parser.ListPlan;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

final class TruffleListCommand {
    private TruffleListCommand() {}

    static int run(String input) throws IOException {
        Path path = Path.of(input);
        if (!input.endsWith(".atto") || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("expected a regular non-symlink .atto file");
        byte[] bytes;
        try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            bytes = stream.readNBytes(131073);
        }
        if (bytes.length > 131072) throw new IOException("source exceeds bounded profile");
        String source = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        return (int) ListGuestRoot.compile(ListPlan.check(source)).call();
    }
}
