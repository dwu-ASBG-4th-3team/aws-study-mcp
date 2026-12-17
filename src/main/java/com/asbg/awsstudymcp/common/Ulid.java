package com.asbg.awsstudymcp.common;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;

// 문자열 정렬 순서가 생성 순서와 같아서 SK = QA#{ULID}만으로 최신순 조회가 된다.
// monotonic: 같은 밀리초(또는 시계가 뒤로 간 경우)에는 직전 값의 난수부를 1 증가시킨다.
// 단조 증가는 한 JVM 안에서만 보장된다.
public final class Ulid {

	private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
	private static final long MASK_40 = (1L << 40) - 1;
	private static final int TIME_LENGTH = 10;
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final Generator DEFAULT = new Generator(Clock.systemUTC(), RANDOM);

	private Ulid() {
	}

	public static String next() {
		return DEFAULT.next();
	}

	// 주어진 시각의 ULID를 만들되 previous보다 반드시 큰 값을 돌려준다.
	// 다른 서버가 만든 previous의 시각이 더 뒤라면(시계 차이) previous에 1을 더한다.
	public static String after(String previous, Instant now) {
		String candidate = encode(now.toEpochMilli(), RANDOM.nextLong() & MASK_40, RANDOM.nextLong() & MASK_40);
		if (previous == null || candidate.substring(0, TIME_LENGTH).compareTo(previous.substring(0, TIME_LENGTH)) > 0) {
			return candidate;
		}
		return increment(previous);
	}

	private static String increment(String ulid) {
		char[] out = ulid.toCharArray();
		for (int i = out.length - 1; i >= 0; i--) {
			int digit = Arrays.binarySearch(ALPHABET, out[i]);
			if (digit < 0) {
				throw new IllegalArgumentException("not a ULID: " + ulid);
			}
			if (digit < ALPHABET.length - 1) {
				out[i] = ALPHABET[digit + 1];
				return new String(out);
			}
			out[i] = ALPHABET[0];
		}
		throw new IllegalStateException("ULID overflow");
	}

	static final class Generator {

		private final Clock clock;
		private final SecureRandom random;

		private long lastTime = -1;
		// 난수부 80비트를 상위 40비트와 하위 40비트로 나눠 보관한다.
		private long hi;
		private long lo;

		Generator(Clock clock, SecureRandom random) {
			this.clock = clock;
			this.random = random;
		}

		synchronized String next() {
			long now = clock.millis();
			if (now > lastTime) {
				lastTime = now;
				hi = random.nextLong() & MASK_40;
				lo = random.nextLong() & MASK_40;
			}
			else {
				increment();
			}
			return encode(lastTime, hi, lo);
		}

		private void increment() {
			lo = (lo + 1) & MASK_40;
			if (lo == 0) {
				hi = (hi + 1) & MASK_40;
				// 80비트가 넘치면 시각을 올려 순서를 유지한다.
				if (hi == 0) {
					lastTime++;
				}
			}
		}

	}

	private static String encode(long time, long hi, long lo) {
		char[] out = new char[26];
		write(out, 0, 10, time);
		write(out, 10, 8, hi);
		write(out, 18, 8, lo);
		return new String(out);
	}

	private static void write(char[] out, int offset, int length, long value) {
		for (int i = offset + length - 1; i >= offset; i--) {
			out[i] = ALPHABET[(int) (value & 31)];
			value >>>= 5;
		}
	}

}
