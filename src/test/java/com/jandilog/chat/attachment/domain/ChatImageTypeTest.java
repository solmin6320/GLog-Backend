package com.jandilog.chat.attachment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.jandilog.chat.attachment.support.ChatImages;

// 받는 이미지 형식과 매직 바이트 확인
class ChatImageTypeTest {

	@Test
	void 네_가지_형식만_정확한_표기로_받는다() {
		assertThat(ChatImageType.of("image/png")).contains(ChatImageType.PNG);
		assertThat(ChatImageType.of("image/jpeg")).contains(ChatImageType.JPEG);
		assertThat(ChatImageType.of("image/gif")).contains(ChatImageType.GIF);
		assertThat(ChatImageType.of("image/webp")).contains(ChatImageType.WEBP);
		for (String other : new String[] { "image/jpg", "IMAGE/PNG", "image/png ", "image/png;charset=x",
				"image/svg+xml", "image/bmp", "text/html", "application/octet-stream", "", null }) {
			assertThat(ChatImageType.of(other)).as(String.valueOf(other)).isEmpty();
		}
	}

	@Test
	void 보기_주소_파일_이름은_형식별_고정_이름이고_inline이다() {
		assertThat(ChatImageType.PNG.inlineDisposition()).isEqualTo("inline; filename=\"image.png\"");
		assertThat(ChatImageType.JPEG.inlineDisposition()).isEqualTo("inline; filename=\"image.jpg\"");
		assertThat(ChatImageType.GIF.inlineDisposition()).isEqualTo("inline; filename=\"image.gif\"");
		assertThat(ChatImageType.WEBP.inlineDisposition()).isEqualTo("inline; filename=\"image.webp\"");
	}

	@Test
	void 각_형식은_자기_매직_바이트에만_맞는다() {
		byte[][] samples = { ChatImages.png(16), ChatImages.jpeg(16), ChatImages.gif(16), ChatImages.webp(16) };
		ChatImageType[] types = ChatImageType.values();
		for (int t = 0; t < types.length; t++) {
			for (int s = 0; s < samples.length; s++) {
				assertThat(types[t].matches(samples[s])).as(types[t] + " vs sample " + s).isEqualTo(t == s);
			}
		}
	}

	@Test
	void GIF는_87a와_89a를_모두_받고_WEBP는_RIFF와_WEBP_표시를_둘_다_본다() {
		assertThat(ChatImageType.GIF.matches("GIF87a....".getBytes())).isTrue();
		assertThat(ChatImageType.GIF.matches("GIF88a....".getBytes())).isFalse();
		assertThat(ChatImageType.WEBP.matches("RIFF\0\0\0\0WAVEfmt ".getBytes())).isFalse();
		assertThat(ChatImageType.WEBP.matches("RIFF\0\0\0\0WEBP".getBytes())).isTrue();
	}

	@Test
	void 비었거나_짧거나_HTML이면_맞지_않는다() {
		for (ChatImageType type : ChatImageType.values()) {
			assertThat(type.matches(null)).isFalse();
			assertThat(type.matches(new byte[0])).isFalse();
			assertThat(type.matches(new byte[] { (byte) 0x89 })).isFalse();
			assertThat(type.matches(ChatImages.html(16))).isFalse();
		}
		assertThat(ChatImageType.WEBP.matches("RIFF\0\0\0\0WEB".getBytes())).isFalse();
	}

}
