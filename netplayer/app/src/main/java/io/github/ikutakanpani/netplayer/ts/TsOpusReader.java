/*
 * Copyright 2026 The NetPlayer Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.ikutakanpani.netplayer.ts;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.container.OpusUtil;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.TsPayloadReader;
import androidx.media3.extractor.ts.TsPayloadReader.TrackIdGenerator;
import java.util.Arrays;

/**
 * TS に入った Opus の音声を読む（仕様書 7.2 節 T8）。Media3 の TS の読み手は Opus を読まない。
 *
 * <p>入り方（"Opus in MPEG-TS" の決まり。FFmpeg が書く形）:
 *
 * <ul>
 *   <li>ストリームの種類は 0x06（PES のプライベートデータ）。記述子に、登録記述子（タグ 0x05、"Opus"）と、
 *       拡張記述子（タグ 0x7F、拡張タグ 0x80、チャンネルの構成の番号）が付く
 *   <li>PES の中身は、「制御の見出し + Opus のパケット」の並び。1 つの PES に何組も入る。制御の見出しは、
 *       11 ビットの同期（0x3FF）、3 つの印（先頭の切り捨て、末尾の切り捨て、拡張）、予約 2 ビット、パケットの長さ
 *       （0xFF が続く間は足し続け、0xFF でないバイトで終わる）、印に応じた値（切り捨ての量は各 2 バイト、拡張は
 *       長さ 1 バイト + 中身）
 * </ul>
 *
 * <p>出すもの: Opus のパケット 1 つを 1 つのサンプルにする。時刻は、PES の時刻を最初のパケットに付け、続きは
 * パケットの長さ（先頭のバイトから分かる）を足していく。時刻がまだ一度も来ていない間のパケットは捨てる。
 * 形式は、最初のパケットで出す（Ogg と同じ形の見出し "OpusHead" を作る。先頭の切り捨ての量が付いていれば、
 * それを、見出しの「先頭で捨てるサンプル数」にする）。
 *
 * <p>チャンネルの構成は、モノラル（1）とステレオ（2）、3〜8 チャンネルの決まった並び（3〜8）を受ける。
 * 実物で確かめたのはステレオだけ。ほかの番号（2 本のモノラル、拡張の形）は読まない。
 */
public final class TsOpusReader implements ElementaryStreamReader {

  /** 3〜8 チャンネルの、流れの数・組になった流れの数・並び（Vorbis と同じ決まり）。添字は チャンネル数 - 3。 */
  private static final int[][] SURROUND = {
    {2, 1, 0, 2, 1},
    {2, 2, 0, 1, 2, 3},
    {3, 2, 0, 4, 1, 2, 3},
    {4, 2, 0, 4, 1, 2, 3, 5},
    {4, 3, 0, 4, 1, 2, 3, 5, 6},
    {5, 3, 0, 6, 1, 2, 3, 4, 5, 7},
  };

  /** 先頭の切り捨ての量が付いていないときの値（FFmpeg の Opus のエンコーダの既定。6.5 ミリ秒）。 */
  private static final int DEFAULT_PRE_SKIP = 312;

  @Nullable private final String language;
  private final @C.RoleFlags int roleFlags;
  private final int channelCount;
  private final String containerMimeType;

  /** PES 1 つ分の中身をためる所。 */
  private byte[] pes = new byte[4096];
  private int pesLength;

  private TrackOutput output;
  private String formatId;
  private boolean formatSent;

  /** 次に出すサンプルの時刻。まだ時刻が来ていなければ C.TIME_UNSET。 */
  private long timeUs = C.TIME_UNSET;
  /** いまためている PES の時刻。 */
  private long pesTimeUs = C.TIME_UNSET;

  private final ParsableByteArray sample = new ParsableByteArray();

  private TsOpusReader(
      @Nullable String language, @C.RoleFlags int roleFlags, int channelCount, String containerMimeType) {
    this.language = language;
    this.roleFlags = roleFlags;
    this.channelCount = channelCount;
    this.containerMimeType = containerMimeType;
  }

  /**
   * 記述子の並びが Opus のものなら、読み手を作る。Opus でないとき、チャンネルの構成が読めない形のときは null。
   *
   * @param descriptors PMT の、このストリームの記述子の並び
   */
  @Nullable
  public static TsOpusReader create(
      byte[] descriptors, @Nullable String language, @C.RoleFlags int roleFlags, String containerMimeType) {
    boolean opus = false;
    int channelConfig = -1;
    int position = 0;
    while (position + 2 <= descriptors.length) {
      int tag = descriptors[position] & 0xFF;
      int length = descriptors[position + 1] & 0xFF;
      int body = position + 2;
      if (body + length > descriptors.length) {
        break;
      }
      if (tag == 0x05 && length >= 4) {
        opus = descriptors[body] == 'O' && descriptors[body + 1] == 'p'
            && descriptors[body + 2] == 'u' && descriptors[body + 3] == 's';
      } else if (tag == 0x7F && length >= 2 && (descriptors[body] & 0xFF) == 0x80) {
        channelConfig = descriptors[body + 1] & 0xFF;
      }
      position = body + length;
    }
    if (!opus || channelConfig < 1 || channelConfig > 8) {
      return null;
    }
    return new TsOpusReader(language, roleFlags, channelConfig, containerMimeType);
  }

  @Override
  public void seek() {
    pesLength = 0;
    pesTimeUs = C.TIME_UNSET;
    timeUs = C.TIME_UNSET;
  }

  @Override
  public void createTracks(ExtractorOutput extractorOutput, TrackIdGenerator idGenerator) {
    idGenerator.generateNewId();
    formatId = idGenerator.getFormatId();
    output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_AUDIO);
  }

  @Override
  public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
    // 前の PES が、終わりの知らせなしに次へ移ったときの残りを出す
    flushPes();
    this.pesTimeUs = pesTimeUs;
  }

  @Override
  public void consume(ParsableByteArray data) {
    int count = data.bytesLeft();
    if (pesLength + count > pes.length) {
      pes = Arrays.copyOf(pes, Math.max(pes.length * 2, pesLength + count));
    }
    data.readBytes(pes, pesLength, count);
    pesLength += count;
  }

  @Override
  public void packetFinished() {
    flushPes();
  }

  /** ためた PES の中身から、Opus のパケットを順に取り出して出す。 */
  private void flushPes() {
    int length = pesLength;
    pesLength = 0;
    if (length == 0 || output == null) {
      return;
    }
    if (pesTimeUs != C.TIME_UNSET) {
      timeUs = pesTimeUs;
      pesTimeUs = C.TIME_UNSET;
    }
    int position = 0;
    while (position + 3 <= length) {
      int header = ((pes[position] & 0xFF) << 8) | (pes[position + 1] & 0xFF);
      if ((header & 0xFFE0) != 0x7FE0) {
        // 同期が合わない。この PES の残りは捨てる（次の PES は見出しから始まる）
        return;
      }
      boolean hasStartTrim = (header & 0x10) != 0;
      boolean hasEndTrim = (header & 0x08) != 0;
      boolean hasExtension = (header & 0x04) != 0;
      int p = position + 2;
      int size = 0;
      while (true) {
        if (p >= length) {
          return;
        }
        int value = pes[p++] & 0xFF;
        size += value;
        if (value != 0xFF) {
          break;
        }
      }
      int startTrim = -1;
      if (hasStartTrim) {
        if (p + 2 > length) {
          return;
        }
        startTrim = ((pes[p] & 0x1F) << 8) | (pes[p + 1] & 0xFF);
        p += 2;
      }
      if (hasEndTrim) {
        p += 2;
      }
      if (hasExtension) {
        if (p >= length) {
          return;
        }
        p += 1 + (pes[p] & 0xFF);
      }
      if (size == 0 || p + size > length) {
        return;
      }
      emit(p, size, startTrim);
      position = p + size;
    }
  }

  private void emit(int offset, int size, int startTrim) {
    if (timeUs == C.TIME_UNSET) {
      // 時刻がまだ分からない（時刻のない PES から始まった）。捨てる
      return;
    }
    if (!formatSent) {
      output.format(
          new Format.Builder()
              .setId(formatId)
              .setContainerMimeType(containerMimeType)
              .setSampleMimeType(MimeTypes.AUDIO_OPUS)
              .setChannelCount(channelCount)
              .setSampleRate(OpusUtil.SAMPLE_RATE)
              .setInitializationData(
                  OpusUtil.buildInitializationData(
                      opusHead(channelCount, startTrim >= 0 ? startTrim : DEFAULT_PRE_SKIP)))
              .setLanguage(language)
              .setRoleFlags(roleFlags)
              .build());
      formatSent = true;
    }
    // パケットの長さ（時間）は、先頭の 1〜2 バイトから分かる
    long durationUs =
        OpusUtil.getPacketDurationUs(new byte[] {pes[offset], size > 1 ? pes[offset + 1] : 0});
    sample.reset(pes, offset + size);
    sample.setPosition(offset);
    output.sampleData(sample, size);
    output.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, size, /* offset= */ 0, /* cryptoData= */ null);
    timeUs += durationUs;
  }

  /** Ogg の Opus と同じ形の見出し（OpusHead）を作る。 */
  static byte[] opusHead(int channels, int preSkip) {
    boolean surround = channels > 2;
    byte[] head = new byte[surround ? 21 + channels : 19];
    byte[] magic = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'};
    System.arraycopy(magic, 0, head, 0, 8);
    head[8] = 1; // 版
    head[9] = (byte) channels;
    head[10] = (byte) preSkip; // 先頭で捨てるサンプル数（リトルエンディアン）
    head[11] = (byte) (preSkip >> 8);
    int rate = OpusUtil.SAMPLE_RATE; // 元の周波数（リトルエンディアン）
    head[12] = (byte) rate;
    head[13] = (byte) (rate >> 8);
    head[14] = (byte) (rate >> 16);
    head[15] = (byte) (rate >> 24);
    // 16〜17: 出力の増幅（0）。18: チャンネルの並びの種類（0 = モノラル・ステレオ、1 = 3〜8 チャンネル）
    if (surround) {
      int[] layout = SURROUND[channels - 3];
      head[18] = 1;
      head[19] = (byte) layout[0];
      head[20] = (byte) layout[1];
      for (int i = 0; i < channels; i++) {
        head[21 + i] = (byte) layout[2 + i];
      }
    }
    return head;
  }
}
