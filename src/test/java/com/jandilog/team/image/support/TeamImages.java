package com.jandilog.team.image.support;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.zip.CRC32;

import javax.imageio.ImageIO;

// 실제로 열리는 작은 그림과, 그 머리말이나 부가 정보만 바꾼 파일
public final class TeamImages {

	public static final String SECRET = "GPS-37.5665-126.9780";

	private TeamImages() {
	}

	public static byte[] png(int width, int height) {
		return encode("png", width, height, BufferedImage.TYPE_INT_ARGB);
	}

	public static byte[] jpeg(int width, int height) {
		return encode("jpg", width, height, BufferedImage.TYPE_INT_RGB);
	}

	// 점마다 색이 무작위라 거의 압축되지 않는 그림
	public static byte[] noisePng(int width, int height) {
		return noise("png", width, height, BufferedImage.TYPE_INT_ARGB);
	}

	public static byte[] noiseJpeg(int width, int height) {
		return noise("jpg", width, height, BufferedImage.TYPE_INT_RGB);
	}

	private static byte[] noise(String format, int width, int height, int type) {
		BufferedImage image = new BufferedImage(width, height, type);
		Random random = new Random(1);
		for (int i = 0; i < width * height; i++) {
			image.setRGB(i % width, i / width, random.nextInt());
		}
		return write(format, image);
	}

	public static BufferedImage decode(byte[] bytes) {
		try {
			return ImageIO.read(new ByteArrayInputStream(bytes));
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static byte[] encode(String format, int width, int height, int type) {
		BufferedImage image = new BufferedImage(width, height, type);
		for (int y = 0; y < height; y++) {
			for (int x = 0; x < width; x++) {
				image.setRGB(x, y, (x < width / 2 ? Color.RED : Color.BLUE).getRGB());
			}
		}
		return write(format, image);
	}

	private static byte[] write(String format, BufferedImage image) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try {
			ImageIO.write(image, format, out);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return out.toByteArray();
	}

	// 파일은 작은데 머리말의 가로 · 세로만 큰 png
	public static byte[] pngClaiming(int width, int height) {
		byte[] bytes = png(8, 8);
		ByteBuffer.wrap(bytes).putInt(16, width).putInt(20, height).putInt(29, crc(bytes, 12, 17));
		return bytes;
	}

	// 파일은 작은데 머리말의 가로 · 세로만 큰 jpg
	public static byte[] jpegClaiming(int width, int height) {
		byte[] bytes = jpeg(8, 8);
		int sof = indexOf(bytes, new byte[] {(byte) 0xFF, (byte) 0xC0});
		ByteBuffer.wrap(bytes).putShort(sof + 5, (short) height).putShort(sof + 7, (short) width);
		return bytes;
	}

	// Exif(APP1)에 위치를 넣은 jpg
	public static byte[] jpegWithExif(int width, int height) {
		byte[] body = ("Exif\0\0" + SECRET).getBytes(StandardCharsets.ISO_8859_1);
		ByteBuffer segment = ByteBuffer.allocate(4 + body.length).putShort((short) 0xFFE1)
				.putShort((short) (2 + body.length)).put(body);
		return insert(jpeg(width, height), 2, segment.array());
	}

	// 텍스트 조각(tEXt)에 위치를 넣은 png
	public static byte[] pngWithText(int width, int height) {
		return insert(png(width, height), 33, pngChunk("tEXt", ("Comment\0" + SECRET).getBytes(StandardCharsets.ISO_8859_1)));
	}

	// 스캔 시작 표시를 많이 넣은 jpg
	public static byte[] jpegWithScans(int count) {
		byte[] scan = {(byte) 0xFF, (byte) 0xDA, 0, 8, 1, 1, 0, 0, 63, 0};
		ByteBuffer scans = ByteBuffer.allocate(scan.length * count);
		for (int i = 0; i < count; i++) {
			scans.put(scan);
		}
		byte[] jpeg = jpeg(8, 8);
		return insert(jpeg, jpeg.length - 2, scans.array());
	}

	public static boolean contains(byte[] bytes, String text) {
		return indexOf(bytes, text.getBytes(StandardCharsets.ISO_8859_1)) >= 0;
	}

	private static byte[] pngChunk(String type, byte[] body) {
		byte[] chunk = ByteBuffer.allocate(12 + body.length).putInt(body.length)
				.put(type.getBytes(StandardCharsets.US_ASCII)).put(body).putInt(0).array();
		ByteBuffer.wrap(chunk).putInt(8 + body.length, crc(chunk, 4, 4 + body.length));
		return chunk;
	}

	private static int crc(byte[] bytes, int from, int length) {
		CRC32 crc = new CRC32();
		crc.update(bytes, from, length);
		return (int) crc.getValue();
	}

	private static byte[] insert(byte[] bytes, int at, byte[] part) {
		return ByteBuffer.allocate(bytes.length + part.length).put(bytes, 0, at).put(part)
				.put(bytes, at, bytes.length - at).array();
	}

	private static int indexOf(byte[] bytes, byte[] target) {
		for (int i = 0; i <= bytes.length - target.length; i++) {
			int matched = 0;
			while (matched < target.length && bytes[i + matched] == target[matched]) {
				matched++;
			}
			if (matched == target.length) {
				return i;
			}
		}
		return -1;
	}

}
