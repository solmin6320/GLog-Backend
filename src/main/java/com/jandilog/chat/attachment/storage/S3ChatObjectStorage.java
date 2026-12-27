package com.jandilog.chat.attachment.storage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

// S3 비공개 버킷. 업로드는 presigned PUT(Content-Type·Content-Length·If-None-Match 서명), 보기는 presigned GET
public class S3ChatObjectStorage implements ChatObjectStorage, AutoCloseable {

	private static final int DELETE_BATCH = 1000;

	private static final Logger log = LoggerFactory.getLogger(S3ChatObjectStorage.class);

	private final S3Client s3;
	private final S3Presigner presigner;
	private final String bucket;

	public S3ChatObjectStorage(S3Client s3, S3Presigner presigner, String bucket) {
		this.s3 = s3;
		this.presigner = presigner;
		this.bucket = bucket;
	}

	@Override
	public boolean enabled() {
		return true;
	}

	// 서명한 헤더를 그대로 실어야 올라간다. 같은 키에 다시 올려 확인을 마친 파일을 바꾸지 못하게 If-None-Match: *를 넣는다
	@Override
	public PresignedUpload presignUpload(String key, String contentType, long size, Duration ttl) {
		PutObjectRequest put = PutObjectRequest.builder().bucket(bucket).key(key).contentType(contentType)
				.contentLength(size).ifNoneMatch("*").build();
		try {
			PresignedPutObjectRequest presigned = presigner.presignPutObject(
					PutObjectPresignRequest.builder().signatureDuration(ttl).putObjectRequest(put).build());
			List<PresignedUpload.Header> headers = new ArrayList<>();
			for (Map.Entry<String, List<String>> header : presigned.signedHeaders().entrySet()) {
				if (!"host".equals(header.getKey().toLowerCase(Locale.ROOT))) {
					headers.add(new PresignedUpload.Header(header.getKey(), String.join(",", header.getValue())));
				}
			}
			headers.sort((a, b) -> a.name().compareTo(b.name()));
			return new PresignedUpload(presigned.url().toString(), headers, presigned.expiration());
		} catch (SdkException e) {
			throw new ChatStorageException("업로드 주소 서명 실패", e);
		}
	}

	@Override
	public void store(String key, byte[] bytes, String contentType) {
		try {
			s3.putObject(b -> b.bucket(bucket).key(key).contentType(contentType).ifNoneMatch("*"),
					RequestBody.fromBytes(bytes));
		} catch (SdkException e) {
			throw new ChatStorageException("객체 저장 실패", e);
		}
	}

	@Override
	public String presignDownload(String key, String contentType, String contentDisposition, Duration ttl) {
		GetObjectRequest get = GetObjectRequest.builder().bucket(bucket).key(key).responseContentType(contentType)
				.responseContentDisposition(contentDisposition).build();
		try {
			return presigner.presignGetObject(
					GetObjectPresignRequest.builder().signatureDuration(ttl).getObjectRequest(get).build()).url()
					.toString();
		} catch (SdkException e) {
			throw new ChatStorageException("보기 주소 서명 실패", e);
		}
	}

	@Override
	public Optional<StoredObject> head(String key) {
		try {
			HeadObjectResponse response = s3.headObject(b -> b.bucket(bucket).key(key));
			return Optional.of(new StoredObject(response.contentLength(), response.contentType()));
		} catch (NoSuchKeyException e) {
			return Optional.empty();
		} catch (S3Exception e) {
			if (e.statusCode() == 404) {
				return Optional.empty();
			}
			// 버킷 전체 ListBucket 권한이 없으면 없는 객체도 403으로 온다(역할은 정한 접두사만 받는다). 권한 설정이 틀렸을 때 보이게 남긴다
			if (e.statusCode() == 403) {
				log.warn("S3 객체 확인이 403이에요. 올리지 않은 파일이거나 인스턴스 역할 권한이 틀렸어요. (key={})", key);
				return Optional.empty();
			}
			throw new ChatStorageException("객체 확인 실패", e);
		} catch (SdkException e) {
			throw new ChatStorageException("객체 확인 실패", e);
		}
	}

	@Override
	public byte[] readHead(String key, int length) {
		try {
			return s3.getObjectAsBytes(b -> b.bucket(bucket).key(key).range("bytes=0-" + (length - 1)))
					.asByteArray();
		} catch (SdkException e) {
			throw new ChatStorageException("객체 앞부분 읽기 실패", e);
		}
	}

	@Override
	public void delete(String key) {
		try {
			s3.deleteObject(b -> b.bucket(bucket).key(key));
		} catch (SdkException e) {
			throw new ChatStorageException("객체 삭제 실패", e);
		}
	}

	@Override
	public void deletePrefix(String prefix) {
		try {
			for (ListObjectsV2Response page : s3.listObjectsV2Paginator(b -> b.bucket(bucket).prefix(prefix))) {
				List<ObjectIdentifier> ids = new ArrayList<>();
				for (S3Object object : page.contents()) {
					ids.add(ObjectIdentifier.builder().key(object.key()).build());
				}
				for (int from = 0; from < ids.size(); from += DELETE_BATCH) {
					List<ObjectIdentifier> batch = ids.subList(from, Math.min(ids.size(), from + DELETE_BATCH));
					DeleteObjectsResponse response = s3
							.deleteObjects(b -> b.bucket(bucket).delete(d -> d.objects(batch).quiet(true)));
					if (response.hasErrors() && !response.errors().isEmpty()) {
						throw new ChatStorageException("객체 " + response.errors().size() + "개 삭제 실패", null);
					}
				}
			}
		} catch (SdkException e) {
			throw new ChatStorageException("접두사 삭제 실패", e);
		}
	}

	@Override
	public void close() {
		presigner.close();
		s3.close();
	}

}
