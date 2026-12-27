package com.jandilog.team.image.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.Color;
import java.awt.color.ColorSpace;
import java.awt.color.ICC_ColorSpace;
import java.awt.color.ICC_Profile;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

import com.jandilog.chat.attachment.domain.ChatImageType;
import com.jandilog.chat.attachment.support.ChatImages;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.team.image.support.TeamImages;

// 팀 이미지 확인과 다시 저장 (기능명세서 2장 '팀 이미지')
class TeamImageCodecTest {

	private final TeamImageCodec codec = new TeamImageCodec();

	private void assertInvalid(ChatImageType type, byte[] source) {
		assertThatThrownBy(() -> codec.reencode(type, source)).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.TEAM_IMAGE_INVALID));
	}

	@Test
	void png와_jpg는_1024까지_같은_형식으로_다시_저장한다() {
		byte[] png = codec.reencode(ChatImageType.PNG, TeamImages.png(1024, 1024));
		byte[] jpeg = codec.reencode(ChatImageType.JPEG, TeamImages.jpeg(1024, 512));

		assertThat(ChatImageType.PNG.matches(png)).isTrue();
		assertThat(ChatImageType.JPEG.matches(jpeg)).isTrue();
		BufferedImage pngImage = TeamImages.decode(png);
		assertThat(pngImage.getWidth()).isEqualTo(1024);
		assertThat(pngImage.getRGB(10, 10)).isEqualTo(Color.RED.getRGB());
		assertThat(pngImage.getRGB(1000, 10)).isEqualTo(Color.BLUE.getRGB());
		BufferedImage jpegImage = TeamImages.decode(jpeg);
		assertThat(jpegImage.getHeight()).isEqualTo(512);
		assertThat(new Color(jpegImage.getRGB(10, 10)).getRed()).isGreaterThan(240);
	}

	@Test
	void 투명한_png와_팔레트_png도_그대로_남는다() throws Exception {
		BufferedImage clear = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
		BufferedImage palette = new BufferedImage(16, 16, BufferedImage.TYPE_BYTE_INDEXED);
		palette.setRGB(3, 3, Color.RED.getRGB());

		assertThat(TeamImages.decode(codec.reencode(ChatImageType.PNG, bytes(clear, "png"))).getRGB(5, 5) >>> 24)
				.isZero();
		assertThat(TeamImages.decode(codec.reencode(ChatImageType.PNG, bytes(palette, "png"))).getRGB(3, 3))
				.isEqualTo(Color.RED.getRGB());
	}

	@Test
	void 위치_같은_부가_정보는_지운다() {
		byte[] exif = TeamImages.jpegWithExif(64, 64);
		byte[] text = TeamImages.pngWithText(64, 64);
		assertThat(TeamImages.contains(exif, TeamImages.SECRET)).isTrue();
		assertThat(TeamImages.contains(text, TeamImages.SECRET)).isTrue();

		byte[] jpeg = codec.reencode(ChatImageType.JPEG, exif);
		byte[] png = codec.reencode(ChatImageType.PNG, text);

		assertThat(TeamImages.contains(jpeg, "Exif")).isFalse();
		assertThat(TeamImages.contains(jpeg, TeamImages.SECRET)).isFalse();
		assertThat(TeamImages.contains(png, TeamImages.SECRET)).isFalse();
		assertThat(TeamImages.contains(png, "tEXt")).isFalse();
	}

	@Test
	void 색_프로필이_든_jpg는_sRGB로_바꾸고_프로필은_남기지_않는다() throws Exception {
		ICC_ColorSpace linear = new ICC_ColorSpace(ICC_Profile.getInstance(ColorSpace.CS_LINEAR_RGB));
		ComponentColorModel model = new ComponentColorModel(linear, false, false, BufferedImage.OPAQUE,
				DataBuffer.TYPE_BYTE);
		BufferedImage image = new BufferedImage(model, model.createCompatibleWritableRaster(32, 32), false, null);
		for (int i = 0; i < 32 * 32; i++) {
			image.getRaster().setPixel(i % 32, i / 32, new int[] {55, 55, 55});
		}
		byte[] source = bytes(image, "jpg");
		assertThat(TeamImages.contains(source, "ICC_PROFILE")).isTrue();

		byte[] result = codec.reencode(ChatImageType.JPEG, source);

		assertThat(TeamImages.contains(result, "ICC_PROFILE")).isFalse();
		// 선형 55는 sRGB로 약 128이다
		assertThat(new Color(TeamImages.decode(result).getRGB(16, 16)).getGreen()).isBetween(120, 136);
	}

	@Test
	void 가로나_세로가_1024를_넘으면_받지_않는다() {
		assertInvalid(ChatImageType.PNG, TeamImages.png(1025, 10));
		assertInvalid(ChatImageType.JPEG, TeamImages.jpeg(10, 1025));
	}

	@Test
	void 머리말만_큰_그림은_풀지_않고_거절한다() {
		// 풀면 수 GB라 디코드했다면 메모리 부족으로 끝난다
		assertInvalid(ChatImageType.PNG, TeamImages.pngClaiming(30_000, 30_000));
		assertInvalid(ChatImageType.JPEG, TeamImages.jpegClaiming(60_000, 60_000));
	}

	@Test
	void 스캔을_지나치게_많이_넣은_jpg는_풀지_않고_거절한다() {
		assertInvalid(ChatImageType.JPEG, TeamImages.jpegWithScans(101));
	}

	@Test
	void 신고한_형식과_내용이_다르거나_깨진_파일은_거절한다() {
		byte[] png = TeamImages.png(64, 64);
		assertInvalid(ChatImageType.JPEG, png);
		assertInvalid(ChatImageType.PNG, TeamImages.jpeg(64, 64));
		assertInvalid(ChatImageType.PNG, ChatImages.html(2000));
		// 앞부분만 맞는 가짜 그림
		assertInvalid(ChatImageType.PNG, ChatImages.png(2000));
		assertInvalid(ChatImageType.JPEG, ChatImages.jpeg(2000));
		assertInvalid(ChatImageType.PNG, Arrays.copyOf(png, 40));
		assertInvalid(ChatImageType.PNG, new byte[0]);
	}

	@Test
	void 토큰은_매번_다르고_주소에_쓸_수_있는_32자다() {
		Set<String> tokens = new HashSet<>();
		for (int i = 0; i < 1000; i++) {
			String token = TeamImageTokens.next();
			assertThat(TeamImageTokens.isValid(token)).isTrue();
			tokens.add(token);
		}
		assertThat(tokens).hasSize(1000);
		for (String wrong : new String[] {null, "", "a", "a".repeat(31), "a".repeat(33), "a".repeat(31) + "/",
				"a".repeat(32) + "\n"}) {
			assertThat(TeamImageTokens.isValid(wrong)).as(String.valueOf(wrong)).isFalse();
		}
	}

	private static byte[] bytes(BufferedImage image, String format) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		assertThat(ImageIO.write(image, format, out)).isTrue();
		return out.toByteArray();
	}

}
