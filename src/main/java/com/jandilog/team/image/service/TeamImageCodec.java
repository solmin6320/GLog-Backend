package com.jandilog.team.image.service;

import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ColorConvertOp;
import java.awt.image.Raster;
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

// 올린 그림을 확인하고 부가 정보 없이 작게 다시 저장한다(png · jpg). 디스크 캐시 없이 메모리 스트림만 쓴다.
// 가로 · 세로는 머리말만 읽어 먼저 확인한다: 작은 파일이 큰 그림으로 풀리며 힙을 채우는 것을 막는다
@Component
public class TeamImageCodec {

	static final int MAX_SIDE = 1024;
	// 저장하는 그림의 긴 변. 로그인 없이 읽는 파일이라 응답이 앱 스레드와 메모리를 오래 잡지 않게 작게 둔다 (보안 점검 H-1)
	static final int STORED_SIDE = 256;
	// 다시 저장한 파일의 상한. 압축되지 않는 256×256 투명 png도 약 263KB라 안에 든다
	static final int MAX_OUTPUT_BYTES = 300 * 1024;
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
			byte[] result = write(type, shrink(plain(read(type, source))));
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

	// 채널당 8비트 sRGB로 옮긴다. 색 프로필과 16비트 값은 여기서 없어진다
	private static BufferedImage plain(BufferedImage image) {
		int width = image.getWidth();
		int height = image.getHeight();
		boolean alpha = image.getColorModel().hasAlpha();
		ColorSpace space = image.getColorModel().getColorSpace();
		if (space.getType() == ColorSpace.TYPE_GRAY) {
			return result(grayPixels(image), width, height, alpha);
		}
		BufferedImage source = space.isCS_sRGB() ? image
				: new ColorConvertOp(null).filter(image, new BufferedImage(width, height, bufferType(alpha)));
		return result(source.getRGB(0, 0, width, height, null, 0, width), width, height, alpha);
	}

	// 회색 값을 그대로 옮긴다. JDK의 색 변환은 회색을 선형 값으로 보고 밝게 만든다
	private static int[] grayPixels(BufferedImage image) {
		int width = image.getWidth();
		Raster raster = image.getRaster();
		int max = (1 << image.getColorModel().getComponentSize(0)) - 1;
		boolean alpha = image.getColorModel().hasAlpha();
		int[] pixels = new int[width * image.getHeight()];
		for (int i = 0; i < pixels.length; i++) {
			int x = i % width;
			int y = i / width;
			int gray = raster.getSample(x, y, 0) * 255 / max;
			int opacity = alpha ? raster.getSample(x, y, 1) * 255 / max : 255;
			pixels[i] = opacity << 24 | gray << 16 | gray << 8 | gray;
		}
		return pixels;
	}

	// 긴 변이 STORED_SIDE를 넘으면 비율을 지켜 줄인다. 작은 그림은 그대로 둔다
	private static BufferedImage shrink(BufferedImage image) {
		int width = image.getWidth();
		int height = image.getHeight();
		int longest = Math.max(width, height);
		if (longest <= STORED_SIDE) {
			return image;
		}
		int newWidth = Math.max(1, Math.round((float) width * STORED_SIDE / longest));
		int newHeight = Math.max(1, Math.round((float) height * STORED_SIDE / longest));
		int[] source = image.getRGB(0, 0, width, height, null, 0, width);
		int[] pixels = new int[newWidth * newHeight];
		for (int y = 0; y < newHeight; y++) {
			for (int x = 0; x < newWidth; x++) {
				pixels[y * newWidth + x] = average(source, width, (double) x * width / newWidth,
						(double) (x + 1) * width / newWidth, (double) y * height / newHeight,
						(double) (y + 1) * height / newHeight);
			}
		}
		return result(pixels, newWidth, newHeight, image.getColorModel().hasAlpha());
	}

	// 새 점 하나가 덮는 원본 영역의 평균색. 걸친 넓이와 불투명도만큼 섞는다
	private static int average(int[] source, int width, double left, double right, double top, double bottom) {
		double area = 0;
		double alpha = 0;
		double red = 0;
		double green = 0;
		double blue = 0;
		int height = source.length / width;
		for (int y = (int) top; y < Math.min(height, Math.ceil(bottom)); y++) {
			double rowWeight = Math.min(bottom, y + 1) - Math.max(top, y);
			for (int x = (int) left; x < Math.min(width, Math.ceil(right)); x++) {
				double weight = rowWeight * (Math.min(right, x + 1) - Math.max(left, x));
				int argb = source[y * width + x];
				double visible = weight * (argb >>> 24);
				area += weight;
				alpha += visible;
				red += visible * (argb >> 16 & 0xFF);
				green += visible * (argb >> 8 & 0xFF);
				blue += visible * (argb & 0xFF);
			}
		}
		if (alpha == 0) {
			return 0;
		}
		return (int) Math.round(alpha / area) << 24 | (int) Math.round(red / alpha) << 16
				| (int) Math.round(green / alpha) << 8 | (int) Math.round(blue / alpha);
	}

	private static BufferedImage result(int[] pixels, int width, int height, boolean alpha) {
		BufferedImage image = new BufferedImage(width, height, bufferType(alpha));
		image.setRGB(0, 0, width, height, pixels, 0, width);
		return image;
	}

	private static int bufferType(boolean alpha) {
		return alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB;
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
