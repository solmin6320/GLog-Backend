package com.jandilog.chat.attachment.domain;

import java.util.Set;

// 받지 않는 실행 파일. 주소를 발급할 때 확장자로, 보낼 때 파일 앞부분으로 가린다 (기능명세서 12장 '파일 첨부').
// js·py·sh 같은 소스 코드는 받는다
public final class ChatExecutable {

	// PE 머리말이 보통 들어오는 앞부분 길이
	public static final int HEAD_LENGTH = 4096;

	private static final Set<String> EXTENSIONS = Set.of(
			// Windows 프로그램·설치 파일
			"exe", "com", "scr", "pif", "cpl", "dll", "sys", "drv", "ocx", "msi", "msix", "msixbundle", "msp", "mst",
			"appx", "appxbundle", "appinstaller", "application", "gadget",
			// Windows에서 누르면 바로 도는 스크립트와 바로 가기
			"bat", "cmd", "vbs", "vbe", "jse", "wsf", "wsh", "hta", "msc", "chm", "reg", "inf", "lnk", "url", "scf",
			// macOS · Linux
			"app", "dmg", "pkg", "command", "so", "dylib", "run", "deb", "rpm", "appimage", "desktop",
			// 휴대폰 앱 · Java
			"apk", "aab", "xapk", "ipa", "jar", "jnlp", "class", "dex");

	private static final int PE_OFFSET_AT = 0x3C;
	private static final int[][] MAGICS = {
			// ELF
			{ 0x7F, 'E', 'L', 'F' },
			// Mach-O 32 · 64비트와 여러 CPU용(Java class도 같은 값)
			{ 0xFE, 0xED, 0xFA, 0xCE }, { 0xFE, 0xED, 0xFA, 0xCF }, { 0xCE, 0xFA, 0xED, 0xFE },
			{ 0xCF, 0xFA, 0xED, 0xFE }, { 0xCA, 0xFE, 0xBA, 0xBE }, { 0xCA, 0xFE, 0xBA, 0xBF },
			// Android dex
			{ 'd', 'e', 'x', '\n' },
			// Windows 바로 가기
			{ 0x4C, 0, 0, 0, 0x01, 0x14, 0x02, 0 } };

	private ChatExecutable() {
	}

	public static boolean hasExecutableExtension(String name) {
		return EXTENSIONS.contains(ChatFileName.extension(name));
	}

	// 이름을 바꿔 올린 실행 파일. size는 파일 전체 크기
	public static boolean looksExecutable(byte[] head, long size) {
		for (int[] magic : MAGICS) {
			if (startsWith(head, 0, magic)) {
				return true;
			}
		}
		return isWindowsProgram(head, size);
	}

	// 'MZ'로 시작하는 글 파일이 있어, 머리말이 가리키는 자리의 PE 표시까지 본다
	private static boolean isWindowsProgram(byte[] head, long size) {
		if (!startsWith(head, 0, new int[] { 'M', 'Z' }) || head.length < PE_OFFSET_AT + 4) {
			return false;
		}
		long offset = 0;
		for (int i = 3; i >= 0; i--) {
			offset = offset << 8 | head[PE_OFFSET_AT + i] & 0xFF;
		}
		if (offset + 4 > size) {
			return false;
		}
		// 표시가 읽은 앞부분 밖이면 실행 파일로 본다
		return offset + 4 > head.length || startsWith(head, (int) offset, new int[] { 'P', 'E', 0, 0 });
	}

	private static boolean startsWith(byte[] data, int offset, int[] prefix) {
		if (data.length < offset + prefix.length) {
			return false;
		}
		for (int i = 0; i < prefix.length; i++) {
			if ((data[offset + i] & 0xFF) != prefix[i]) {
				return false;
			}
		}
		return true;
	}

}
