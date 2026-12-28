import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 跨平台纯 JDK 17 SHA-256 校验和文件生成器（输出 GNU sha256sum 标准双空格格式）。
 *
 * <p>用法：{@code java scripts/sha256sum.java <output-checksums-file> <target-file>...}</p>
 *
 * @author Ateng
 * @since 2026-12-28
 */
public final class sha256sum {

    private static final int BUFFER_SIZE = 8192;

    private sha256sum() {
    }

    public static void main(String[] args) throws IOException, NoSuchAlgorithmException {
        if (args.length < 2) {
            System.err.println("用法: java scripts/sha256sum.java <output-checksums-file> <target-file>...");
            System.exit(1);
        }
        Path outputFile = Path.of(args[0]);
        Path parent = outputFile.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        StringBuilder content = new StringBuilder();
        HexFormat hexFormat = HexFormat.of();
        byte[] buffer = new byte[BUFFER_SIZE];

        for (int i = 1; i < args.length; i++) {
            Path target = Path.of(args[i]);
            if (!Files.isRegularFile(target)) {
                throw new IOException("待计算校验和的文件不存在: " + target.toAbsolutePath());
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(target)) {
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    if (read > 0) {
                        digest.update(buffer, 0, read);
                    }
                }
            }
            String hex = hexFormat.formatHex(digest.digest());
            String fileName = target.getFileName().toString();
            // GNU sha256sum 标准文本格式：<64-hex>  <filename>\n
            content.append(hex).append("  ").append(fileName).append('\n');
        }

        Files.writeString(outputFile, content.toString(), StandardCharsets.UTF_8);
        System.out.println("[OK] 已生成 SHA-256 校验和清单: " + outputFile);
    }
}
