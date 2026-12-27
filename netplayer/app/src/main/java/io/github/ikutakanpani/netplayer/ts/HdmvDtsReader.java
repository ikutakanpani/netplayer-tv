/*
 * Copyright (C) 2016 The Android Open Source Project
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
// 変更の記録: AndroidX Media3 1.11.2 の androidx.media3.extractor.ts.DtsReader を写して直したもの。
// BD の形式の TS（M2TS）の DTS・DTS-HD を、「1 つの音のまとまり = 1 つのサンプル」にして出す。
//
// BD の DTS-HD は、1 つの音のまとまりが 2 つの PES に分かれて届く。中核（同期語 7F FE 80 01）の PES と、
// 拡張（同期語 64 58 20 25）の PES で、2 つは同じ時刻。FFmpeg の dca のデコーダは、中核の直後に拡張が続く
// 1 つの入力を DTS-HD として復号するので、2 つをつないで 1 つのサンプルにする（MP4・MKV の DTS-HD と同じ形）。
// 元の版も、時刻のある PES が中核から順に届く限りは同じ形で出す。直したのは、そうでないときに止まる所:
//  1. 時刻（PTS）がまだ一度も来ていない間のまとまりは捨てる。元の版は、そこで例外を投げ、再生が止まる
//  2. 時刻のない PES が途中に来たら、前のまとまりから数えた時刻を使う（BroadcastAdtsReader と同じ考え）
//  3. 中核のない拡張は、いつでも捨てる。元の版は、最初の中核を見る前の拡張を、拡張だけのサンプルとして出す。
//     dca のデコーダは、中核のない拡張（中核との差分で符号化したもの）を受け取ると、やり直せない種類の
//     エラーを返し、再生が止まる
//  4. 拡張のヘッダは、長さ（nuExtSSFsize）だけを読む。元の版はヘッダの全体を解析し、音声の組が複数ある
//     などの並びで例外を投げる。拡張の長さが読めないときは、中核だけのサンプルにする
//  5. 中核のヘッダの値（AMODE・SFREQ・FSIZE）が範囲の外なら、同期語に見えただけとして探し直す。
//     元の版は、表の外の AMODE で配列の範囲の例外を投げる
//  6. 形式（チャンネル数・サンプリング周波数）は中核のヘッダから取り、最初の中核のヘッダで出す。
//     MIME は作るときに渡されたもの（ストリームの種類から呼び出し側が決める）。途中で変わったら出し直す
//  7. DTS:X の別の形式（DTS-UHD。同期語が別）と、リトルエンディアン・14 ビット詰めの中核は読まない
//     （BD にはない）
//  8. 拡張は、サンプルの中で 4 バイトの境目に置く。中核の長さ（FSIZE）が 4 の倍数でないとき、中核と拡張の
//     間に詰め物を入れる（流れの側に詰め物があっても、なくても、同じ形にする）。FFmpeg の dca のデコーダは、
//     拡張を「中核の長さを 4 の倍数に切り上げた位置」でだけ探す。じかにつなぐと拡張が見つからず、
//     中核だけ（非可逆）の音になる
package io.github.ikutakanpani.netplayer.ts;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.Math.min;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.extractor.DiscardingTrackOutput;
import androidx.media3.extractor.DtsUtil;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.TsPayloadReader;
import androidx.media3.extractor.ts.TsPayloadReader.TrackIdGenerator;

/** BD の形式の TS の DTS・DTS-HD を読み、中核と拡張をつないだサンプルを出す。 */
@UnstableApi
public final class HdmvDtsReader implements ElementaryStreamReader {

  private static final String TAG = "HdmvDtsReader";

  private static final int STATE_FINDING_SYNC = 0;
  private static final int STATE_READING_CORE_HEADER = 1;
  private static final int STATE_READING_CORE = 2;
  private static final int STATE_CHECKING_FOR_EXTSS_AFTER_CORE = 3;
  private static final int STATE_READING_EXTSS_HEADER = 4;
  private static final int STATE_READING_EXTSS = 5;

  /** 中核の同期語（ビッグエンディアン、16 ビット詰め）。 */
  private static final int SYNC_CORE = 0x7FFE8001;

  /** 拡張（extension substream）の同期語。 */
  private static final int SYNC_EXTSS = 0x64582025;

  /** 中核のヘッダのうち、形式と長さを読むのに要る長さ。 */
  private static final int CORE_HEADER_SIZE = 18;

  /** 中核の 1 フレームの最小の長さ（ETSI TS 102 114 の FSIZE の下限 95 に 1 を足したもの）。 */
  private static final int CORE_FRAME_SIZE_MIN = 96;

  /** AMODE のうち、チャンネルの並びが決まっている値の数（これ以上は利用者定義で、DtsUtil の表にない）。 */
  private static final int AMODE_COUNT = 16;

  /** SFREQ のうち、サンプリング周波数が決まっている値（ビットの位置が SFREQ の値）。 */
  private static final int VALID_SFREQ_MASK =
      (1 << 1) | (1 << 2) | (1 << 3) | (1 << 6) | (1 << 7) | (1 << 8) | (1 << 11) | (1 << 12)
          | (1 << 13);

  /** 拡張の先頭のうち、拡張の長さ（nuExtSSFsize）までを読むのに要る長さ。 */
  private static final int EXTSS_PREFIX_SIZE = 10;

  /** 中核と拡張の間に入れる詰め物の、最大の長さ（4 バイトの境目までなので 3）。 */
  private static final int CORE_PADDING_MAX = 3;

  private final ParsableByteArray headerScratchBytes;

  /** 中核と拡張の間に書く詰め物（中身は 0）。 */
  private final ParsableByteArray paddingBytes = new ParsableByteArray(new byte[CORE_PADDING_MAX]);
  @Nullable private final String language;
  private final @C.RoleFlags int roleFlags;
  private final String sampleMimeType;
  private final String containerMimeType;

  /** 時刻が決まらないまとまりの書き込み先（どこにも残さない）。 */
  private final TrackOutput discardOutput = new DiscardingTrackOutput();

  private String formatId;
  private TrackOutput output;

  private int state;
  private int bytesRead;

  /** 同期語を探すための、直前の 4 バイト。 */
  private int syncBytes;

  // 形式
  @Nullable private Format format;
  private int formatKey = C.INDEX_UNSET;

  // いま読んでいるまとまり（中核と、それに続く拡張）
  private TrackOutput currentOutput;
  private long unitTimeUs;
  private long sampleDurationUs;
  private int coreSize;

  /** 中核の終わりから、次の 4 バイトの境目までの長さ（0〜3）。拡張は、この境目から始める。 */
  private int corePadding;

  private int extssSize;

  // 時刻
  /** 届いたがまだ使っていない PES の時刻。次に始まる中核に付ける。 */
  private long pesTimeUs;

  /** 前のまとまりの時刻に、その長さを足したもの。PES の時刻がないときに使う。 */
  private long nextTimeUs;

  /**
   * @param language 言語（PMT の記述子から。なければ null）。
   * @param roleFlags 役割。
   * @param sampleMimeType 形式に入れる MIME（{@link MimeTypes#AUDIO_DTS} か {@link
   *     MimeTypes#AUDIO_DTS_HD}）。同梱の FFmpeg のデコーダは、どちらも dca に対応づける。
   * @param containerMimeType 入れ物の MIME。
   */
  public HdmvDtsReader(
      @Nullable String language,
      @C.RoleFlags int roleFlags,
      String sampleMimeType,
      String containerMimeType) {
    headerScratchBytes = new ParsableByteArray(new byte[CORE_HEADER_SIZE]);
    this.language = language;
    this.roleFlags = roleFlags;
    this.sampleMimeType = sampleMimeType;
    this.containerMimeType = containerMimeType;
    state = STATE_FINDING_SYNC;
    currentOutput = discardOutput;
    unitTimeUs = C.TIME_UNSET;
    pesTimeUs = C.TIME_UNSET;
    nextTimeUs = C.TIME_UNSET;
  }

  @Override
  public void seek() {
    // 読みかけのまとまりは捨てる。形式は変わらないので、出し直さない
    state = STATE_FINDING_SYNC;
    bytesRead = 0;
    syncBytes = 0;
    currentOutput = discardOutput;
    unitTimeUs = C.TIME_UNSET;
    pesTimeUs = C.TIME_UNSET;
    nextTimeUs = C.TIME_UNSET;
  }

  @Override
  public void createTracks(ExtractorOutput extractorOutput, TrackIdGenerator idGenerator) {
    idGenerator.generateNewId();
    formatId = idGenerator.getFormatId();
    output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_AUDIO);
  }

  @Override
  public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
    // 時刻のない PES では、覚えている時刻を未設定で上書きしない
    if (pesTimeUs != C.TIME_UNSET) {
      this.pesTimeUs = pesTimeUs;
    }
  }

  @Override
  public void consume(ParsableByteArray data) {
    // Asserts that createTracks has been called.
    checkNotNull(output);
    while (data.bytesLeft() > 0) {
      switch (state) {
        case STATE_FINDING_SYNC:
          skipToNextCore(data);
          break;
        case STATE_READING_CORE_HEADER:
          if (continueRead(data, headerScratchBytes.getData(), CORE_HEADER_SIZE)) {
            if (parseCoreHeader()) {
              headerScratchBytes.setPosition(0);
              currentOutput.sampleData(headerScratchBytes, CORE_HEADER_SIZE);
              state = STATE_READING_CORE;
            } else {
              // 同期語に見えただけだった。次の同期語を探す
              resetToFindingSync();
            }
          }
          break;
        case STATE_READING_CORE:
          {
            int bytesToRead = min(data.bytesLeft(), coreSize - bytesRead);
            currentOutput.sampleData(data, bytesToRead);
            bytesRead += bytesToRead;
            if (bytesRead == coreSize) {
              // 拡張が続くかどうかは、次の同期語（BD では次の PES の先頭）を見るまで分からない
              bytesRead = 0;
              syncBytes = 0;
              state = STATE_CHECKING_FOR_EXTSS_AFTER_CORE;
            }
          }
          break;
        case STATE_CHECKING_FOR_EXTSS_AFTER_CORE:
          checkForExtssAfterCore(data);
          break;
        case STATE_READING_EXTSS_HEADER:
          if (continueRead(data, headerScratchBytes.getData(), EXTSS_PREFIX_SIZE)) {
            extssSize = parseExtssSize(headerScratchBytes.getData());
            if (extssSize != C.LENGTH_UNSET) {
              // 拡張を使うと決まった。拡張が 4 バイトの境目から始まるように、先に詰め物を書く。
              // 流れの側にあった詰め物は読み捨ててあるので、あってもなくても、ここで書く分だけが入る
              if (corePadding > 0) {
                paddingBytes.setPosition(0);
                currentOutput.sampleData(paddingBytes, corePadding);
              }
              headerScratchBytes.setPosition(0);
              currentOutput.sampleData(headerScratchBytes, EXTSS_PREFIX_SIZE);
              state = STATE_READING_EXTSS;
            } else {
              // 拡張の長さが読めない。拡張は使わず、中核だけのまとまりとして出す
              // （詰め物も、ここまでに読んだ拡張の先頭も、まだ書き込んでいない）
              commitUnit(coreSize, /* offset= */ 0);
              resetToFindingSync();
            }
          }
          break;
        case STATE_READING_EXTSS:
          {
            int bytesToRead = min(data.bytesLeft(), extssSize - bytesRead);
            currentOutput.sampleData(data, bytesToRead);
            bytesRead += bytesToRead;
            if (bytesRead == extssSize) {
              // 中核に（4 バイトの境目から）拡張が続く 1 つのサンプル
              commitUnit(coreSize + corePadding + extssSize, /* offset= */ 0);
              resetToFindingSync();
            }
          }
          break;
        default:
          throw new IllegalStateException();
      }
    }
  }

  @Override
  public void endOfInputReached() {
    // 最後の中核は、次の同期語を待ったままになっている。ここで出す
    if (state == STATE_CHECKING_FOR_EXTSS_AFTER_CORE || state == STATE_READING_EXTSS_HEADER) {
      commitUnit(coreSize, /* offset= */ 0);
    } else if (state == STATE_READING_EXTSS) {
      // 途中までの拡張は使わない。書き込み済みの詰め物と拡張の分を飛ばして、中核だけを指す
      commitUnit(coreSize, /* offset= */ corePadding + bytesRead);
    }
    resetToFindingSync();
  }

  /** まとまりを 1 つのサンプルとして確定する。時刻が決まっていないまとまりは出さない。 */
  private void commitUnit(int size, int offset) {
    if (unitTimeUs != C.TIME_UNSET) {
      output.sampleMetadata(unitTimeUs, C.BUFFER_FLAG_KEY_FRAME, size, offset, null);
    }
  }

  private void resetToFindingSync() {
    state = STATE_FINDING_SYNC;
    bytesRead = 0;
    syncBytes = 0;
  }

  private void startCore() {
    setHeaderScratchBytesFromSyncWord(SYNC_CORE);
    syncBytes = 0;
    state = STATE_READING_CORE_HEADER;
  }

  /**
   * 中核の後ろに拡張が続くかを調べる。続くなら拡張のヘッダを読む状態に、続かないなら中核だけのまとまりを
   * 出して、次の状態にする。
   *
   * <p>拡張は 4 バイトの境目から始まるので、中核の長さが 4 の倍数でないときは、間に詰め物（{@link
   * #corePadding} バイトまで）がありうる。拡張の同期語は、中核の直後から、詰め物の分だけ後ろまでの
   * どこで始まっていても受ける（詰め物を入れない並びも受ける）。ここで読む詰め物は出力へ書かない。
   * 中核の長さが 4 の倍数なら、見るのは直後の 4 バイトだけ。
   */
  private void checkForExtssAfterCore(ParsableByteArray data) {
    while (data.bytesLeft() > 0) {
      syncBytes = (syncBytes << 8) | data.readUnsignedByte();
      bytesRead++;
      if (bytesRead < 4) {
        continue;
      }
      if (syncBytes == SYNC_EXTSS) {
        // 拡張の PES の時刻は中核と同じもの。次の中核へ持ち越さない
        pesTimeUs = C.TIME_UNSET;
        setHeaderScratchBytesFromSyncWord(syncBytes);
        syncBytes = 0;
        state = STATE_READING_EXTSS_HEADER;
        return;
      }
      if (syncBytes == SYNC_CORE) {
        // 拡張は続かず、次の中核が来た。中核だけのまとまりとして出す
        commitUnit(coreSize, /* offset= */ 0);
        startCore();
        return;
      }
      if (bytesRead == 4 + corePadding) {
        // 拡張は続かなかった。中核だけのまとまりとして出す。
        // syncBytes は残す（同期語が、ここで読んだバイトの途中から始まっていても見つかる）
        commitUnit(coreSize, /* offset= */ 0);
        bytesRead = 0;
        state = STATE_FINDING_SYNC;
        return;
      }
    }
  }

  /**
   * 次の中核の同期語まで進める。見つかれば、中核のヘッダを読む状態にする。
   *
   * <p>ここで見つかる拡張は、中核のない拡張（シークの直後や、中核が欠けた所）なので読み飛ばす。
   */
  private void skipToNextCore(ParsableByteArray pesBuffer) {
    while (pesBuffer.bytesLeft() > 0) {
      syncBytes = (syncBytes << 8) | pesBuffer.readUnsignedByte();
      if (syncBytes == SYNC_CORE) {
        startCore();
        return;
      }
      if (syncBytes == SYNC_EXTSS) {
        // 読み飛ばす拡張の PES の時刻を、次の中核に付けない
        pesTimeUs = C.TIME_UNSET;
        syncBytes = 0;
      }
    }
  }

  /**
   * Continues a read from the provided {@code source} into a given {@code target}. It's assumed
   * that the data should be written into {@code target} starting from an offset of zero.
   *
   * @param source The source from which to read.
   * @param target The target into which data is to be read.
   * @param targetLength The target length of the read.
   * @return Whether the target length was reached.
   */
  private boolean continueRead(ParsableByteArray source, byte[] target, int targetLength) {
    int bytesToRead = min(source.bytesLeft(), targetLength - bytesRead);
    source.readBytes(target, bytesRead, bytesToRead);
    bytesRead += bytesToRead;
    return bytesRead == targetLength;
  }

  private void setHeaderScratchBytesFromSyncWord(int syncWord) {
    byte[] headerData = headerScratchBytes.getData();
    headerData[0] = (byte) ((syncWord >> 24) & 0xFF);
    headerData[1] = (byte) ((syncWord >> 16) & 0xFF);
    headerData[2] = (byte) ((syncWord >> 8) & 0xFF);
    headerData[3] = (byte) (syncWord & 0xFF);
    bytesRead = 4;
  }

  /**
   * 中核のヘッダ（ETSI TS 102 114 の 5.3 節）を読み、長さ・時刻・形式を決める。
   *
   * @return ヘッダとして読めたか。読めなければ、同期語に見えただけとして扱う。
   */
  private boolean parseCoreHeader() {
    byte[] header = headerScratchBytes.getData();
    // ビットの並び: SYNC(32) FTYPE(1) SHORT(5) CPF(1) NBLKS(7) FSIZE(14) AMODE(6) SFREQ(4) RATE(5)
    // MIX ほか(10) LFF(2)
    int amode = ((header[7] & 0x0F) << 2) | ((header[8] & 0xC0) >> 6);
    int sfreq = (header[8] & 0x3C) >> 2;
    int lff = (header[10] & 0x06) >> 1;
    int frameSize = DtsUtil.getDtsFrameSize(header);
    if (amode >= AMODE_COUNT
        || (VALID_SFREQ_MASK & (1 << sfreq)) == 0
        || frameSize < CORE_FRAME_SIZE_MIN) {
      return false;
    }

    // 形式を左右する値が変わったときだけ、形式を作り直す（1 秒に約 94 フレームあるので、毎回は作らない）
    int key = (amode << 8) | (sfreq << 4) | lff;
    if (format == null || key != formatKey) {
      Format.Builder builder =
          DtsUtil.parseDtsFormat(
                  header, formatId, language, roleFlags, containerMimeType, /* drmInitData= */ null)
              .buildUpon()
              .setSampleMimeType(sampleMimeType);
      if (!MimeTypes.AUDIO_DTS.equals(sampleMimeType)) {
        // 中核のヘッダのビットレートは中核だけの値。拡張を含む全体の値ではないので、入れない
        builder.setAverageBitrate(Format.NO_VALUE);
      }
      format = builder.build();
      formatKey = key;
      Log.i(
          TAG,
          "format id=" + formatId + " mime=" + sampleMimeType + " channels=" + format.channelCount
              + " sampleRate=" + format.sampleRate);
      output.format(format);
    }

    coreSize = frameSize;
    corePadding = (4 - (frameSize & 3)) & 3;
    sampleDurationUs =
        Util.sampleCountToDurationUs(DtsUtil.parseDtsAudioSampleCount(header), format.sampleRate);

    // このまとまりの時刻。PES の時刻があればそれを使い、なければ前のまとまりから数えた時刻を使う。
    // どちらもない（開始やシークの直後に、時刻のない PES から始まった）なら、このまとまりは捨てる
    unitTimeUs = pesTimeUs != C.TIME_UNSET ? pesTimeUs : nextTimeUs;
    pesTimeUs = C.TIME_UNSET;
    nextTimeUs = unitTimeUs != C.TIME_UNSET ? unitTimeUs + sampleDurationUs : C.TIME_UNSET;
    currentOutput = unitTimeUs != C.TIME_UNSET ? output : discardOutput;
    return true;
  }

  /**
   * 拡張の先頭（ETSI TS 102 114 の 7.5.2 節）から、拡張の全体の長さ（nuExtSSFsize）を読む。
   *
   * @return 拡張の長さ。値がおかしければ {@link C#LENGTH_UNSET}。
   */
  private static int parseExtssSize(byte[] header) {
    // header[4] は UserDefinedBits。header[5] からのビットの並び:
    // nExtSSIndex(2) bHeaderSizeType(1) nuExtSSHeaderSize(8 か 12) nuExtSSFsize(16 か 20)
    long bits =
        ((header[5] & 0xFFL) << 32)
            | ((header[6] & 0xFFL) << 24)
            | ((header[7] & 0xFFL) << 16)
            | ((header[8] & 0xFFL) << 8)
            | (header[9] & 0xFFL);
    int headerSize;
    int frameSize;
    if ((header[5] & 0x20) == 0) {
      headerSize = (int) ((bits >> 29) & 0xFF) + 1;
      frameSize = (int) ((bits >> 13) & 0xFFFF) + 1;
    } else {
      headerSize = (int) ((bits >> 25) & 0xFFF) + 1;
      frameSize = (int) ((bits >> 5) & 0xFFFFF) + 1;
    }
    // 全体はヘッダより短くならない。ここで読んだ先頭より短い値も、おかしい
    return frameSize >= headerSize && frameSize > EXTSS_PREFIX_SIZE ? frameSize : C.LENGTH_UNSET;
  }
}
