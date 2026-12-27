package com.jandilog.team.image.service;

import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ColorConvertOp;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.jandilog.chat.attachment.domain.ChatImageType;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 올린 그림을 확인하고 부가 정보 없이 다시 저장한다(png · jpg). 디스크 캐시 없이 메모리 스트림만 쓴다.
// 가로 · 세로는 머리말만 읽어 먼저 확인한다: 작은 파일이 큰 그림으로 풀리며 힙을 채우는 것을 막는다
@Component
public class TeamImageCodec {

	static final int MAX_SIDE = 1024;
	// 다시 저장한 파일의 상한. 1MB 이하 원본이 이보다 커지는 것은 정상 그림이 아니다
	static final int MAX_OUTPUT_BYTES = 4 * 1024 * 1024;
	// 정상 progressive jpg는 10개 안팎이다. 스캔을 수만 개 넣어 디코드를 몇 분씩 끄는 파일을 막는다
	private static final int MAX_JPEG_SCANS = 100;
	private static final float JPEG_QUALITY = 0.9f;
	// 그림 하나가 풀리면 수 MB라 동시에 여는 수를 묶는다
	private static final int MAX_CONCURRENT = 4;
	private static final long WAIT_SECONDS = 5;

	private static final Logger log = LoggerFactory.getLogger(TeamImageCodec.class);

	private final Semaphore permits = new Semaphore(MAX_CONCURRENT);

	// 형식이 다르거나, 너무 크거나, 그림으로 읽히지 않으면 TEAM_IMAGE_INVALID
	public byte[] reencode(ChatImageType type, byte[] source) {
		if (!type.matches(source) || type == ChatImageType.JPEG && jpegScans(source) > MAX_JPEG_SCANS) {
			throw invalid();
		}
		acquire();
		try {
			byte[] result = write(type, plainColor(read(type, source)));
			if (result.length > MAX_OUTPUT_BYTES) {
				throw invalid();
			}
			return result;
		}
		catch (ApiException e) {
			throw e;
		}
		catch (IOException | RuntimeException e) {
			// 깨진 그림은 JDK 디코더가 여러 RuntimeException으로 알린다
			log.debug("팀 이미지를 읽지 못했어요: {}", e.getClass().getSimpleName());
			throw invalid();
		}
		finally {
			permits.release();
		}
	}

	private void acquire() {
		try {
			if (permits.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS)) {
				return;
			}
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		throw new ApiException(ErrorCode.TEAM_IMAGE_UNAVAILABLE);
	}

	// 부가 정보는 읽지 않는다(압축된 텍스트 조각도 풀지 않는다)
	private static BufferedImage read(ChatImageType type, byte[] source) throws IOException {
		ImageReader reader = ImageIO.getImageReadersByFormatName(formatName(type)).next();
		try (ImageInputStream in = new MemoryCacheImageInputStream(new ByteArrayInputStream(source))) {
			reader.setInput(in, true, true);
			if (reader.getWidth(0) > MAX_SIDE || reader.getHeight(0) > MAX_SIDE) {
				throw invalid();
			}
			return reader.read(0);
		}
		finally {
			reader.dispose();
		}
	}

	// 색 프로필이 든 그림은 sRGB로 바꿔 프로필이 결과 파일에 다시 들어가지 않게 한다
	private static BufferedImage plainColor(BufferedImage image) {
		ColorSpace space = image.getColorModel().getColorSpace();
		if (space.isCS_sRGB() || space == ColorSpace.getInstance(ColorSpace.CS_GRAY)) {
			return image;
		}
		BufferedImage plain = new BufferedImage(image.getWidth(), image.getHeight(),
				image.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
		return new ColorConvertOp(null).filter(image, plain);
	}

	private static byte[] write(ChatImageType type, BufferedImage image) throws IOException {
		ImageWriter writer = ImageIO.getImageWritersByFormatName(formatName(type)).next();
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ImageOutputStream out = new MemoryCacheImageOutputStream(bytes)) {
			writer.setOutput(out);
			ImageWriteParam param = writer.getDefaultWriteParam();
			if (type == ChatImageType.JPEG) {
				param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
				param.setCompressionQuality(JPEG_QUALITY);
			}
			writer.write(null, new IIOImage(image, null, null), param);
		}
		finally {
			writer.dispose();
		}
		return bytes.toByteArray();
	}

	// 스캔 시작 표시(FF DA) 수. 압축된 그림 자료 안의 FF 뒤에는 늘 00이 와서 섞이지 않는다
	private static int jpegScans(byte[] source) {
		int scans = 0;
		for (int i = 1; i < source.length; i++) {
			if (source[i - 1] == (byte) 0xFF && source[i] == (byte) 0xDA) {
				scans++;
			}
		}
		return scans;
	}

	private static String formatName(ChatImageType type) {
		return switch (type) {
			case PNG -> "png";
			case JPEG -> "jpeg";
			default -> throw invalid();
		};
	}

	private static ApiException invalid() {
		return new ApiException(ErrorCode.TEAM_IMAGE_INVALID);
	}

}
