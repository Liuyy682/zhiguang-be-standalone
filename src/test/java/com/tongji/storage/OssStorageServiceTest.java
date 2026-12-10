package com.tongji.storage;

import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSException;
import com.aliyun.oss.model.GetObjectRequest;
import com.aliyun.oss.model.OSSObject;
import com.aliyun.oss.model.ObjectMetadata;
import com.tongji.storage.config.OssProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OssStorageServiceTest {

    @Test
    void returnsOriginalTextAndContentDerivedVersion() {
        String body = "# Post\nHello";
        Fixture fixture = fixture(" Text/Markdown ; charset=UTF-8 ", body.getBytes(StandardCharsets.UTF_8));

        OssStorageService.PostContent result = fixture.service.readPostContent("posts/8/content.md");

        assertEquals(OssStorageService.PostContentStatus.OK, result.status());
        assertEquals(body, result.text());
        assertEquals("d2b7da17c8edba4b59545d667d7715c620efc0adc8bab9f4fffb676cfb5fbe78", result.version());
    }

    @Test
    void detectsOverflowAfterReadingAtMostLimitPlusOne() {
        byte[] body = new byte[256 * 1024 + 10];
        Fixture fixture = fixture("text/plain", body);

        OssStorageService.PostContent result = fixture.service.readPostContent("posts/9/content");

        assertEquals(OssStorageService.PostContentStatus.TOO_LARGE, result.status());
        assertEquals(9, fixture.stream.available());
    }

    @Test
    void rejectsUnsupportedMimeAndMalformedUtf8() {
        Fixture binary = fixture("application/octet-stream", "x".getBytes(StandardCharsets.UTF_8));
        assertEquals(OssStorageService.PostContentStatus.UNSUPPORTED_FORMAT,
                binary.service.readPostContent("posts/1/content").status());

        Fixture malformed = fixture("text/html", new byte[]{(byte) 0xc3, 0x28});
        assertEquals(OssStorageService.PostContentStatus.UNSUPPORTED_FORMAT,
                malformed.service.readPostContent("posts/2/content.html").status());
    }

    @Test
    void blankBodyIsNoContent() {
        Fixture fixture = fixture("text/plain", " \n\t ".getBytes(StandardCharsets.UTF_8));
        assertEquals(OssStorageService.PostContentStatus.NO_CONTENT,
                fixture.service.readPostContent("posts/3/content").status());
    }

    @ParameterizedTest
    @CsvSource({"NoSuchKey, NO_CONTENT", "AccessDenied, READ_FAILED"})
    void distinguishesMissingObjectsFromStorageFailures(String errorCode, OssStorageService.PostContentStatus status) {
        Fixture fixture = fixture("text/plain", new byte[0]);
        OSSException error = mock(OSSException.class);
        when(error.getErrorCode()).thenReturn(errorCode);
        when(fixture.client.getObject(any(GetObjectRequest.class))).thenThrow(error);

        assertEquals(status, fixture.service.readPostContent("posts/3/content").status());
    }

    private Fixture fixture(String contentType, byte[] bytes) {
        OssProperties properties = new OssProperties();
        properties.setEndpoint("oss.example.test");
        properties.setAccessKeyId("test-id");
        properties.setAccessKeySecret("test-secret");
        properties.setBucket("test-bucket");

        OSS client = mock(OSS.class);
        OSSObject object = mock(OSSObject.class);
        ObjectMetadata metadata = mock(ObjectMetadata.class);
        ByteArrayInputStream stream = new ByteArrayInputStream(bytes);
        when(metadata.getContentType()).thenReturn(contentType);
        when(object.getObjectMetadata()).thenReturn(metadata);
        when(object.getObjectContent()).thenReturn(stream);
        when(client.getObject(any(GetObjectRequest.class))).thenReturn(object);

        OssStorageService service = new OssStorageService(properties) {
            @Override
            OSS createClient() {
                return client;
            }
        };
        return new Fixture(service, client, stream);
    }

    private record Fixture(OssStorageService service, OSS client, ByteArrayInputStream stream) {}
}
