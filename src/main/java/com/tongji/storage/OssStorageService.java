package com.tongji.storage;

import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.ClientException;
import com.aliyun.oss.HttpMethod;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.OSSException;
import com.aliyun.oss.common.comm.Protocol;
import com.aliyun.oss.model.GeneratePresignedUrlRequest;
import com.aliyun.oss.model.GetObjectRequest;
import com.aliyun.oss.model.OSSObject;
import com.aliyun.oss.model.ObjectMetadata;
import com.aliyun.oss.model.PutObjectRequest;
import com.tongji.common.exception.BusinessException;
import com.tongji.common.exception.ErrorCode;
import com.tongji.storage.config.OssProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;

@Service
@RequiredArgsConstructor
public class OssStorageService {

    private static final int POST_CONTENT_LIMIT = 256 * 1024;

    private final OssProperties props;

    public enum PostContentStatus {
        OK, NO_CONTENT, TOO_LARGE, UNSUPPORTED_FORMAT, READ_FAILED
    }

    public record PostContent(PostContentStatus status, String text, String version) {}

    /** 读取当前用户已获授权的帖子正文对象；objectKey 必须来自服务端数据。 */
    public PostContent readPostContent(String objectKey) {
        if (!isConfigured()) {
            return new PostContent(PostContentStatus.READ_FAILED, null, null);
        }

        OSS client = null;
        try {
            client = createClient();
            OSSObject object = client.getObject(new GetObjectRequest(props.getBucket(), objectKey));
            try {
                ObjectMetadata metadata = object.getObjectMetadata();
                if (!isSupportedTextType(metadata.getContentType())) {
                    return new PostContent(PostContentStatus.UNSUPPORTED_FORMAT, null, null);
                }
                byte[] bytes = object.getObjectContent().readNBytes(POST_CONTENT_LIMIT + 1);
                if (bytes.length > POST_CONTENT_LIMIT) {
                    return new PostContent(PostContentStatus.TOO_LARGE, null, null);
                }
                String text = decodeUtf8(bytes);
                if (text == null) {
                    return new PostContent(PostContentStatus.UNSUPPORTED_FORMAT, null, null);
                }
                if (text.isBlank()) {
                    return new PostContent(PostContentStatus.NO_CONTENT, null, null);
                }
                return new PostContent(PostContentStatus.OK, text, sha256(bytes));
            } finally {
                // 停止下载，避免关闭流时继续读取未消费的响应内容。
                object.forcedClose();
            }
        } catch (OSSException e) {
            if ("NoSuchKey".equals(e.getErrorCode())) {
                return new PostContent(PostContentStatus.NO_CONTENT, null, null);
            }
            return new PostContent(PostContentStatus.READ_FAILED, null, null);
        } catch (ClientException | IOException e) {
            return new PostContent(PostContentStatus.READ_FAILED, null, null);
        } finally {
            if (client != null) {
                client.shutdown();
            }
        }
    }

    private static String decodeUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static boolean isSupportedTextType(String contentType) {
        if (contentType == null) {
            return false;
        }
        String mime = contentType.split(";", 2)[0].trim();
        return mime.equalsIgnoreCase("text/markdown")
                || mime.equalsIgnoreCase("text/html")
                || mime.equalsIgnoreCase("text/plain");
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private boolean isConfigured() {
        return props.getEndpoint() != null && !props.getEndpoint().isBlank()
                && props.getAccessKeyId() != null && !props.getAccessKeyId().isBlank()
                && props.getAccessKeySecret() != null && !props.getAccessKeySecret().isBlank()
                && props.getBucket() != null && !props.getBucket().isBlank();
    }

    OSS createClient() {
        ClientBuilderConfiguration configuration = new ClientBuilderConfiguration();
        configuration.setProtocol(Protocol.HTTPS);
        configuration.setConnectionTimeout(3000);
        configuration.setSocketTimeout(5000);
        configuration.setMaxErrorRetry(0);
        return new OSSClientBuilder().build(props.getEndpoint(), props.getAccessKeyId(), props.getAccessKeySecret(), configuration);
    }

    public String uploadAvatar(long userId, MultipartFile file) {
        ensureConfigured();

        String original = file.getOriginalFilename();
        String ext = "";
        if (original != null && original.contains(".")) {
            ext = original.substring(original.lastIndexOf('.'));
        }
        String objectKey = props.getFolder() + "/" + userId + "-" + Instant.now().toEpochMilli() + ext;

        OSS client = new OSSClientBuilder().build(props.getEndpoint(), props.getAccessKeyId(), props.getAccessKeySecret());

        try {
            PutObjectRequest request = new PutObjectRequest(props.getBucket(), objectKey, file.getInputStream());
            client.putObject(request);
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "头像文件读取失败");
        } finally {
            client.shutdown();
        }

        return publicUrl(objectKey);
    }

    private String publicUrl(String objectKey) {
        if (props.getPublicDomain() != null && !props.getPublicDomain().isBlank()) {
            return props.getPublicDomain().replaceAll("/$", "") + "/" + objectKey;
        }
        return "https://" + props.getBucket() + "." + props.getEndpoint() + "/" + objectKey;
    }

    /**
     * 生成用于直传的 PUT 预签名 URL。
     * 客户端必须在上传时设置与签名一致的 Content-Type。
     *
     * @param objectKey 目标对象键
     * @param contentType 上传内容类型（如 text/markdown, image/png）
     * @param expiresInSeconds 有效期秒数（建议 300-900）
     * @return 可直接用于 PUT 上传的预签名 URL
     */
    public String generatePresignedPutUrl(String objectKey, String contentType, int expiresInSeconds) {
        ensureConfigured();
        OSS client = new OSSClientBuilder().build(props.getEndpoint(), props.getAccessKeyId(), props.getAccessKeySecret());
        try {
            Date expiration = new Date(System.currentTimeMillis() + expiresInSeconds * 1000L);
            GeneratePresignedUrlRequest request = new GeneratePresignedUrlRequest(props.getBucket(), objectKey, HttpMethod.PUT);
            request.setExpiration(expiration);
            if (contentType != null && !contentType.isBlank()) {
                request.setContentType(contentType);
            }
            URL url = client.generatePresignedUrl(request);
            return url.toString();
        } finally {
            client.shutdown();
        }
    }

    private void ensureConfigured() {
        if (props.getEndpoint() == null || props.getAccessKeyId() == null || props.getAccessKeySecret() == null || props.getBucket() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "对象存储未配置");
        }
    }
}
