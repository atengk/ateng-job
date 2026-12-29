package io.github.atengk.job.server.worker;

import io.github.atengk.job.core.exception.JobValidationException;
import io.github.atengk.job.core.spi.JobJsonCodec;
import io.github.atengk.job.transport.http.protocol.WorkerAuthHeaders;
import jakarta.servlet.http.HttpServletRequest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.zip.GZIPInputStream;

/**
 * {@code /internal/worker/*} 与 {@code /internal/worker/client/*} 共用的安全请求解码器。
 *
 * <p>严格顺序：① 有界读取网络层原始请求体字节 → ② 校验独立机器鉴权与 HMAC 签名（覆盖原始网络字节），
 * 杜绝未认证解压攻击 → ③ 有界解压可选 {@code gzip} 防压缩炸弹 → ④ 反序列化 JSON 并穿透解包核心
 * {@link JobValidationException} 保留精准校验错误码。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
final class WorkerRequestDecoder {

    private static final int READ_BUFFER_SIZE = 8192;

    private final WorkerMachineAuthenticator authenticator;
    private final JobJsonCodec jsonCodec;
    private final int maxDecompressedBodyBytes;

    WorkerRequestDecoder(WorkerMachineAuthenticator authenticator,
                         JobJsonCodec jsonCodec,
                         int maxDecompressedBodyBytes) {
        this.authenticator = Objects.requireNonNull(authenticator, "authenticator 不能为空");
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec 不能为空");
        this.maxDecompressedBodyBytes = Math.max(4096, maxDecompressedBodyBytes);
    }

    <T> AuthenticatedPayload<T> authenticateAndDecode(HttpServletRequest request,
                                                      String canonicalPath,
                                                      Class<T> payloadType) {
        byte[] rawBody = readBoundedBytes(request);
        AuthenticatedWorker worker = authenticator.authenticate(request, canonicalPath, rawBody);
        byte[] jsonBytes = decodeContentEncoding(request, rawBody);
        String jsonText = new String(jsonBytes, StandardCharsets.UTF_8);
        try {
            T payload = jsonCodec.fromJson(jsonText, payloadType);
            if (payload == null) {
                throw WorkerRequestException.badRequest("INVALID_JSON", "请求体 JSON 不能为空");
            }
            return new AuthenticatedPayload<>(worker, payload);
        } catch (WorkerRequestException | JobValidationException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            JobValidationException validation = findValidationCause(ex);
            if (validation != null) {
                throw validation;
            }
            throw WorkerRequestException.badRequest("INVALID_JSON", "请求体 JSON 解析失败: " + ex.getMessage());
        }
    }

    private byte[] readBoundedBytes(HttpServletRequest request) {
        try (InputStream in = request.getInputStream()) {
            return readBoundedStream(in, maxDecompressedBodyBytes);
        } catch (IOException ex) {
            throw WorkerRequestException.badRequest("IO_READ_ERROR", "读取请求体失败: " + ex.getMessage());
        }
    }

    private byte[] decodeContentEncoding(HttpServletRequest request, byte[] rawBody) {
        String encoding = request.getHeader(WorkerAuthHeaders.CONTENT_ENCODING);
        if (encoding == null || encoding.isBlank()) {
            return rawBody;
        }
        String normalized = encoding.trim().toLowerCase(Locale.ROOT);
        if (WorkerAuthHeaders.GZIP_ENCODING.equals(normalized)) {
            try (GZIPInputStream gzipIn = new GZIPInputStream(new ByteArrayInputStream(rawBody))) {
                return readBoundedStream(gzipIn, maxDecompressedBodyBytes);
            } catch (WorkerRequestException ex) {
                throw ex;
            } catch (IOException ex) {
                throw WorkerRequestException.badRequest("INVALID_GZIP", "gzip 请求体解压失败: " + ex.getMessage());
            }
        }
        throw WorkerRequestException.badRequest("UNSUPPORTED_CONTENT_ENCODING", "不支持的 Content-Encoding: " + encoding);
    }

    private static byte[] readBoundedStream(InputStream in, int limitBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(4096, limitBytes));
        byte[] buffer = new byte[READ_BUFFER_SIZE];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > limitBytes) {
                throw WorkerRequestException.payloadTooLarge("请求体超过允许上限 (" + limitBytes + " 字节)");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static JobValidationException findValidationCause(Throwable ex) {
        Throwable cursor = ex.getCause();
        int depth = 0;
        while (cursor != null && depth < 12) {
            if (cursor instanceof JobValidationException jve) {
                return jve;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return null;
    }

    record AuthenticatedPayload<T>(AuthenticatedWorker worker, T payload) {
    }
}
