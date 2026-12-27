// BD の形式の TS（M2TS）の LPCM（ストリームの種類 0x80）を読み、PCM のまま Media3 へ渡す。
// Media3 にこの読み手はないので、新しく書いた（Media3 のソースを写したものではない）。
// 見出しの意味と、チャンネルの並び・詰め物の決まりは、FFmpeg の libavcodec/pcm-bluray.c を仕様の参照として
// 読んだ（コードは写していない）。
//
// 流れの形:
//  - 1 つの PES の中身は「見出し 4 バイト + PCM」。見出しは、PCM の長さ（16 ビット）、チャンネルの割り当て
//    （4 ビット）、サンプリング周波数（4 ビット）、ビット数（2 ビット）、残りは使わない
//  - PCM は符号つきのビッグエンディアン。16 ビットは 2 バイト、20 ビットと 24 ビットは 3 バイト
//    （20 ビットは 24 ビットの器の上位に入る、という前提で読む。この前提は確かめていない。参照にした
//    pcm-bluray.c は 16 ビットと 24 ビットしか復号せず、20 ビットの実物も手元にない。下位に入っていた場合は、
//    音が約 24dB 小さくなる）
//  - 流れの中のチャンネル数は、いつも偶数。奇数の並び（モノラル、3/0、2/1、3/2、3/4）は、最後に 1 チャンネル分の
//    詰め物が入っている
//  - 1 フレームは 1/200 秒（48kHz なら 240 サンプル）。同期語はないので、区切りの手がかりは PES の始まりだけ
//
// 出す形:
//  - 1 フレーム = 1 サンプル。MIME は audio/raw で、ビッグエンディアンのまま出す（形式の pcmEncoding に
//    C.ENCODING_PCM_16BIT_BIG_ENDIAN か C.ENCODING_PCM_24BIT_BIG_ENDIAN を入れる）。Media3 1.11.2 の
//    MediaCodecAudioRenderer は、audio/raw をデコーダなしで DefaultAudioSink へ渡し、DefaultAudioSink は
//    ToInt16PcmAudioProcessor で 16 ビットのリトルエンディアンに直して出す（どちらの形も、その入力として
//    受け付ける）。ここで 16 ビットへ落とさないのは、落とす処理を 1 か所（Media3 の側）にするため
//  - チャンネルは、詰め物を捨て、Android の並びに並べ替える。形式にはチャンネル数しか入れないので、Media3 が
//    チャンネル数から決める並び（Util.getAudioTrackChannelConfig）に合わせる:
//      3: FL FR FC ／ 4: FL FR BL BR ／ 5: FL FR FC BL BR ／ 6: FL FR FC LFE BL BR ／
//      8: FL FR FC LFE BL BR SL SR
//    この並びで表せない 3 つは、チャンネルを足して表す:
//      2/1（L R S）    → 4 チャンネル。S を BL と BR の両方へ入れる
//      3/1（L R C S）  → 5 チャンネル。同じ
//      3/4（LFE なし） → 8 チャンネル。LFE は無音
//    S は、弱めずに BL と BR の両方へ入れる。この機種の HDMI の出力は PCM 2ch で、2 チャンネルへ混ぜるのは
//    OS の側。後ろのチャンネルは、混ぜる側が弱めてから左右へ足す（一般には約 0.7 倍。この機種での値は
//    確かめていない）ので、ここでも弱めると二重になる
//
// 止まらないための扱い:
//  - 見出しが読めない（予約値、長さがチャンネル数と合わない）PES は捨てる
//  - 見出しの長さより PES の中身が短いときは、届いた分を、全チャンネル 1 サンプル分の倍数に切り捨てて出す
//    （FFmpeg は見出しの長さを使わず、PES の中身の長さから数える。それと同じ結果になる）
//  - 時刻（PTS）がまだ一度も来ていない間のフレームは捨てる。時刻のない PES が途中に来たら、前のフレームから
//    数えた時刻を使う（HdmvDtsReader と同じ考え）。前の PES がフレームを出していなければ、数えた時刻は使わない
//  - 形式（PCM）は、最初のフレームがそろった時点で出す。見出しを読んだだけでは出さない（サンプルを 1 つも
//    出せない流れが、再生できる音声のトラックに見えてしまう）
//  - 形式が出ないまま流れが続いたら、非対応の形式（MIME_UNSUPPORTED）を出して、以後は何も読まない。Media3 は、
//    作ったトラックのすべてに形式が出るまで準備を終えないので、何も出さないと、このトラックのせいで再生が
//    始まらない。数えるのは、Media3 の PesReader の手前（TS パケットの入口。createPayloadReader が返す包み）。
//    PesReader は、PES の見出しが読めないと、この読み手を呼ばないため
package io.github.ikutakanpani.netplayer.ts;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.Math.min;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.PesReader;
import androidx.media3.extractor.ts.TsPayloadReader;
import androidx.media3.extractor.ts.TsPayloadReader.TrackIdGenerator;

/** BD の形式の TS の LPCM を読み、1 フレームを 1 つの PCM のサンプルにして出す。 */
@UnstableApi
public final class HdmvLpcmReader implements ElementaryStreamReader {

  /**
   * 見出しが読めない LPCM のトラックに付ける MIME。どのデコーダにも、PCM の出力にも当たらないので、
   * 「非対応の音声」として扱われる。
   */
  public static final String MIME_UNSUPPORTED = "audio/x-hdmv-lpcm";

  /**
   * 元が 20 ビットの音声の形式に付ける印（{@link Format#label}）。形式の上では 24 ビットと区別がつかないので、
   * 画面に出す名前のために付ける。
   */
  public static final String LABEL_20_BIT = "20bit";

  private static final String TAG = "HdmvLpcmReader";

  /** 次の PES の始まりまで読み捨てる。 */
  private static final int STATE_SKIPPING = 0;

  private static final int STATE_READING_HEADER = 1;
  private static final int STATE_READING_FRAME = 2;

  private static final int HEADER_SIZE = 4;

  /**
   * 形式が出ないまま、これを超える数の PES が来たら、非対応の形式を出す。1 つの PES は 1/200 秒なので、
   * 約 0.3 秒分。
   */
  private static final int PES_COUNT_BEFORE_GIVING_UP = 64;

  /**
   * 形式が出ないまま、これを超えるバイト数が来たら、非対応の形式を出す（PES の始まりが見つからない流れでも、
   * 待ちすぎないため）。1 つの PES は、いちばん大きい形（8 チャンネル・24 ビット・192kHz）で約 23KB。
   */
  private static final int BYTES_BEFORE_GIVING_UP = 512 * 1024;

  /** 流れの中のチャンネル数（詰め物を含む）。添え字は見出しのチャンネルの割り当て。0 は予約値。 */
  private static final int[] SOURCE_CHANNEL_COUNTS = {0, 2, 0, 2, 4, 4, 4, 4, 6, 6, 8, 8, 0, 0, 0, 0};

  /**
   * 出すチャンネルごとの、流れの中での位置。添え字は見出しのチャンネルの割り当て。-1 は無音を入れる。
   *
   * <p>流れの中の並び（BD の決まり）: 1: M ／ 3: L R ／ 4: L R C ／ 5: L R S ／ 6: L R C S ／ 7: L R LS RS ／
   * 8: L R C LS RS ／ 9: L R C LS RS LFE ／ 10: L R C LS Rls Rrs RS ／ 11: L R C LS Rls Rrs RS LFE
   * （Rls・Rrs は後ろの左右。3/4 の LS・RS は横の左右）。
   */
  private static final int[][] CHANNEL_MAPS = {
    null,
    {0}, // モノラル
    null,
    {0, 1}, // ステレオ
    {0, 1, 2}, // 3/0: FL FR FC
    {0, 1, 2, 2}, // 2/1: FL FR BL(S) BR(S)
    {0, 1, 2, 3, 3}, // 3/1: FL FR FC BL(S) BR(S)
    {0, 1, 2, 3}, // 2/2: FL FR BL BR
    {0, 1, 2, 3, 4}, // 3/2: FL FR FC BL BR
    {0, 1, 2, 5, 3, 4}, // 3/2+LFE: FL FR FC LFE BL BR
    {0, 1, 2, -1, 4, 5, 3, 6}, // 3/4: FL FR FC （無音） BL BR SL SR
    {0, 1, 2, 7, 4, 5, 3, 6}, // 3/4+LFE: FL FR FC LFE BL BR SL SR
    null,
    null,
    null,
    null,
  };

  @Nullable private final String language;
  private final @C.RoleFlags int roleFlags;
  private final String containerMimeType;

  private final byte[] header = new byte[HEADER_SIZE];

  /** 出力へ書くときの包み。 */
  private final ParsableByteArray outputData = new ParsableByteArray();

  /** 流れのままの 1 フレーム（見出しを除く）。足りなければ作り直す。 */
  private byte[] frame = new byte[0];

  /** 並べ替えたあとの 1 フレーム。並べ替えが要るときだけ使う。 */
  private byte[] mapped = new byte[0];

  private String formatId;
  private TrackOutput output;

  private int state;
  private int bytesRead;

  // 形式
  /** いちばん新しい見出しから作った形式。出力へ出すのは、フレームがそろったとき。 */
  @Nullable private Format format;

  /** 形式を左右する見出しの値をまとめたもの。変わったら形式を作り直す。 */
  private int formatKey = C.INDEX_UNSET;

  /** 出力へ出してある形式の {@link #formatKey}。まだ出していなければ未設定。 */
  private int outputFormatKey = C.INDEX_UNSET;

  /** 非対応の形式を出した。以後は何も読まない。 */
  private boolean unsupported;

  private int sourceChannelCount;
  private int[] channelMap = new int[0];

  /** 並べ替えも詰め物もない（流れのまま出せる）。 */
  private boolean passThrough;

  private int bytesPerSample;
  private int sampleRate;

  // いま読んでいるフレーム
  private int frameSize;
  private long frameTimeUs;

  // 時刻
  /** いまの PES の時刻（なければ未設定）。この PES の最初のフレームに付ける。 */
  private long pesTimeUs;

  /** 前のフレームの時刻に、その長さを足したもの。PES の時刻がないときに使う。 */
  private long nextTimeUs;

  /** いまの PES から、フレームを取り出した（時刻がなくて捨てたものを含む）。 */
  private boolean frameInPes;

  /**
   * BD の形式の TS の LPCM の流れ 1 本を読む、TS の中身の読み手を作る。
   *
   * <p>返すのは、この読み手を Media3 の PesReader で包み、さらに「形式が出ないまま流れが続いたら、非対応の形式を
   * 出す」ための数え上げを足したもの。
   *
   * @param language 言語（PMT の記述子から。なければ null）。
   * @param roleFlags 役割。
   * @param containerMimeType 入れ物の MIME。
   */
  public static TsPayloadReader createPayloadReader(
      @Nullable String language, @C.RoleFlags int roleFlags, String containerMimeType) {
    return new PayloadReader(new HdmvLpcmReader(language, roleFlags, containerMimeType));
  }

  private HdmvLpcmReader(
      @Nullable String language, @C.RoleFlags int roleFlags, String containerMimeType) {
    this.language = language;
    this.roleFlags = roleFlags;
    this.containerMimeType = containerMimeType;
    state = STATE_SKIPPING;
    frameTimeUs = C.TIME_UNSET;
    pesTimeUs = C.TIME_UNSET;
    nextTimeUs = C.TIME_UNSET;
  }

  @Override
  public void seek() {
    // 読みかけのフレームは捨て、次の PES の始まりから読み直す。形式は変わらないので、出し直さない
    state = STATE_SKIPPING;
    bytesRead = 0;
    frameTimeUs = C.TIME_UNSET;
    pesTimeUs = C.TIME_UNSET;
    nextTimeUs = C.TIME_UNSET;
    frameInPes = false;
  }

  @Override
  public void createTracks(ExtractorOutput extractorOutput, TrackIdGenerator idGenerator) {
    idGenerator.generateNewId();
    formatId = idGenerator.getFormatId();
    output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_AUDIO);
  }

  @Override
  public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
    // 前の PES がフレームを 1 つも出さなかった（中身がない、見出しの途中で終わった、など）なら、数えてきた
    // 時刻は、そこで 1 フレーム分ずれている。使わない
    if (!frameInPes) {
      nextTimeUs = C.TIME_UNSET;
    }
    frameInPes = false;
    // PES の中身は、いつも見出しから始まるので、PES の時刻は、その PES のフレームにだけ付ける。
    // 時刻のない PES では未設定になり、前のフレームから数えた時刻を使う（前の PES の時刻を持ち越さない）
    this.pesTimeUs = pesTimeUs;
    // 前の PES の読みかけ（長さが足りなかった）は捨てる
    state = unsupported ? STATE_SKIPPING : STATE_READING_HEADER;
    bytesRead = 0;
  }

  @Override
  public void consume(ParsableByteArray data) {
    // Asserts that createTracks has been called.
    checkNotNull(output);
    while (data.bytesLeft() > 0) {
      switch (state) {
        case STATE_SKIPPING:
          data.skipBytes(data.bytesLeft());
          break;
        case STATE_READING_HEADER:
          if (continueRead(data, header, HEADER_SIZE)) {
            bytesRead = 0;
            if (parseHeader()) {
              state = STATE_READING_FRAME;
            } else {
              // この PES は読めない。数えてきた時刻も、ここで切れる
              state = STATE_SKIPPING;
              pesTimeUs = C.TIME_UNSET;
              nextTimeUs = C.TIME_UNSET;
            }
          }
          break;
        case STATE_READING_FRAME:
          if (continueRead(data, frame, frameSize)) {
            outputFrame();
            // 同じ PES に続きがあれば、次の見出しとして読む
            bytesRead = 0;
            state = STATE_READING_HEADER;
          }
          break;
        default:
          throw new IllegalStateException();
      }
    }
  }

  @Override
  public void packetFinished() {
    // フレームの途中で PES が終わった = 見出しの長さより、PES の中身が短い。届いた分を、全チャンネル
    // 1 サンプル分の倍数に切り捨てて出す。正しい流れでは、フレームは PES の終わりでちょうどそろうので、
    // ここには読みかけが残らない
    if (state == STATE_READING_FRAME) {
      int blockSize = sourceChannelCount * bytesPerSample;
      int size = bytesRead - bytesRead % blockSize;
      if (size > 0) {
        frameSize = size;
        outputFrame();
      }
    }
    // 次の PES の始まりまで、何も読まない
    state = STATE_SKIPPING;
    bytesRead = 0;
  }

  /**
   * {@code source} から {@code target} の先頭へ、{@code targetLength} バイトになるまで読み足す。
   *
   * @return {@code targetLength} バイトがそろったか。
   */
  private boolean continueRead(ParsableByteArray source, byte[] target, int targetLength) {
    int bytesToRead = min(source.bytesLeft(), targetLength - bytesRead);
    source.readBytes(target, bytesRead, bytesToRead);
    bytesRead += bytesToRead;
    return bytesRead == targetLength;
  }

  /**
   * 見出しを読み、フレームの長さ・時刻・形式を決める。形式は作るだけで、出力へはまだ出さない。
   *
   * @return 見出しとして読めたか。
   */
  private boolean parseHeader() {
    // ビットの並び: 長さ(16) チャンネルの割り当て(4) サンプリング周波数(4) ビット数(2) ほか(6)
    int size = ((header[0] & 0xFF) << 8) | (header[1] & 0xFF);
    int assignment = (header[2] & 0xF0) >> 4;
    int rateCode = header[2] & 0x0F;
    int bitsCode = (header[3] & 0xC0) >> 6;

    int sourceChannels = SOURCE_CHANNEL_COUNTS[assignment];
    int rate;
    switch (rateCode) {
      case 1:
        rate = 48000;
        break;
      case 4:
        rate = 96000;
        break;
      case 5:
        rate = 192000;
        break;
      default:
        rate = Format.NO_VALUE;
        break;
    }
    if (sourceChannels == 0 || rate == Format.NO_VALUE || bitsCode == 0) {
      // 予約値
      return false;
    }
    // 16 ビットは 2 バイト。20 ビットと 24 ビットは 3 バイト
    int sampleBytes = bitsCode == 1 ? 2 : 3;
    if (size == 0 || size % (sourceChannels * sampleBytes) != 0) {
      // 長さが、全チャンネル 1 サンプル分の倍数になっていない。見出しではないものを読んでいる
      return false;
    }

    // 形式を左右する値が変わったときだけ、形式を作り直す（1 秒に 200 フレームあるので、毎回は作らない）。
    // 出力へ出すのは、このフレームがそろったとき（outputFrame）
    int key = (assignment << 8) | (rateCode << 4) | bitsCode;
    if (format == null || key != formatKey) {
      int[] map = CHANNEL_MAPS[assignment];
      boolean sameOrder = map.length == sourceChannels;
      for (int i = 0; sameOrder && i < map.length; i++) {
        sameOrder = map[i] == i;
      }
      sourceChannelCount = sourceChannels;
      channelMap = map;
      passThrough = sameOrder;
      bytesPerSample = sampleBytes;
      sampleRate = rate;
      int bitrate = rate * map.length * sampleBytes * 8;
      format =
          new Format.Builder()
              .setId(formatId)
              .setContainerMimeType(containerMimeType)
              .setSampleMimeType(MimeTypes.AUDIO_RAW)
              .setChannelCount(map.length)
              .setSampleRate(rate)
              .setPcmEncoding(
                  sampleBytes == 2
                      ? C.ENCODING_PCM_16BIT_BIG_ENDIAN
                      : C.ENCODING_PCM_24BIT_BIG_ENDIAN)
              .setAverageBitrate(bitrate)
              .setPeakBitrate(bitrate)
              .setLanguage(language)
              .setRoleFlags(roleFlags)
              .setLabel(bitsCode == 2 ? LABEL_20_BIT : null)
              .build();
      formatKey = key;
      Log.i(
          TAG,
          "format id=" + formatId + " assignment=" + assignment + " channels=" + map.length
              + " sampleRate=" + rate + " bits=" + (bitsCode == 1 ? 16 : bitsCode == 2 ? 20 : 24));
    }

    frameSize = size;
    if (frame.length < size) {
      frame = new byte[size];
    }
    // このフレームの時刻。PES の時刻があればそれを使い、なければ前のフレームから数えた時刻を使う。
    // どちらもない（開始やシークの直後に、時刻のない PES から始まった）なら、このフレームは捨てる
    frameTimeUs = pesTimeUs != C.TIME_UNSET ? pesTimeUs : nextTimeUs;
    pesTimeUs = C.TIME_UNSET;
    return true;
  }

  /**
   * そろった 1 フレーム（{@link #frame} の先頭から {@link #frameSize} バイト）を、詰め物を捨てて並べ替え、1 つの
   * サンプルとして出す。形式をまだ出していなければ（または変わっていれば）、先に形式を出す。
   */
  private void outputFrame() {
    frameInPes = true;
    // 形式は、時刻がなくてこのフレームを捨てるときも、先に出す（準備を待たせない）
    if (outputFormatKey != formatKey) {
      output.format(checkNotNull(format));
      outputFormatKey = formatKey;
    }
    int blockSize = sourceChannelCount * bytesPerSample;
    int blockCount = frameSize / blockSize;
    long timeUs = frameTimeUs;
    nextTimeUs =
        timeUs != C.TIME_UNSET
            ? timeUs + Util.sampleCountToDurationUs(blockCount, sampleRate)
            : C.TIME_UNSET;
    if (timeUs == C.TIME_UNSET) {
      return;
    }

    byte[] out;
    int outSize;
    if (passThrough) {
      out = frame;
      outSize = frameSize;
    } else {
      outSize = blockCount * channelMap.length * bytesPerSample;
      if (mapped.length < outSize) {
        mapped = new byte[outSize];
      }
      out = mapped;
      int outPosition = 0;
      for (int block = 0; block < blockCount; block++) {
        int blockStart = block * blockSize;
        for (int source : channelMap) {
          if (source < 0) {
            for (int i = 0; i < bytesPerSample; i++) {
              out[outPosition + i] = 0;
            }
          } else {
            int sourcePosition = blockStart + source * bytesPerSample;
            for (int i = 0; i < bytesPerSample; i++) {
              out[outPosition + i] = frame[sourcePosition + i];
            }
          }
          outPosition += bytesPerSample;
        }
      }
    }
    outputData.reset(out, outSize);
    output.sampleData(outputData, outSize);
    output.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, outSize, /* offset= */ 0, null);
  }

  /** 形式（PCM か、非対応）を出力へ出したか。 */
  private boolean hasOutputFormat() {
    return unsupported || outputFormatKey != C.INDEX_UNSET;
  }

  /** 読めない LPCM として、非対応の形式を出す。以後は何も読まない。 */
  private void outputUnsupportedFormat() {
    unsupported = true;
    state = STATE_SKIPPING;
    bytesRead = 0;
    checkNotNull(output)
        .format(
            new Format.Builder()
                .setId(formatId)
                .setContainerMimeType(containerMimeType)
                .setSampleMimeType(MIME_UNSUPPORTED)
                .setLanguage(language)
                .setRoleFlags(roleFlags)
                .build());
  }

  /**
   * {@link HdmvLpcmReader} を Media3 の PesReader で包んだ、TS の中身の読み手。TS パケットの中身は、そのまま
   * PesReader へ流す。形式が出るまでの間だけ、流れた PES の数とバイト数を数え、決めた量を超えたら、非対応の
   * 形式を出させる（HdmvTrueHdCoreReader と同じ数え方）。
   */
  private static final class PayloadReader implements TsPayloadReader {

    private final HdmvLpcmReader reader;
    private final PesReader pesReader;

    private int pesCountWithoutFormat;
    private long bytesWithoutFormat;

    PayloadReader(HdmvLpcmReader reader) {
      this.reader = reader;
      pesReader = new PesReader(reader);
    }

    @Override
    public void init(
        TimestampAdjuster timestampAdjuster,
        ExtractorOutput extractorOutput,
        TrackIdGenerator idGenerator) {
      // トラックは内側の読み手（HdmvLpcmReader）が作る
      pesReader.init(timestampAdjuster, extractorOutput, idGenerator);
    }

    @Override
    public void seek() {
      pesReader.seek();
    }

    @Override
    public void consume(ParsableByteArray data, @Flags int flags) throws ParserException {
      // 読まなかった分は、呼び出し側（TsExtractor）が TS パケットの終わりまで飛ばす
      if (reader.unsupported) {
        return;
      }
      if (!reader.hasOutputFormat()) {
        if ((flags & FLAG_PAYLOAD_UNIT_START_INDICATOR) != 0) {
          pesCountWithoutFormat++;
        }
        bytesWithoutFormat += data.bytesLeft();
        if (pesCountWithoutFormat > PES_COUNT_BEFORE_GIVING_UP
            || bytesWithoutFormat > BYTES_BEFORE_GIVING_UP) {
          Log.w(
              TAG,
              "no readable frame in " + pesCountWithoutFormat + " PES packets, "
                  + bytesWithoutFormat + " bytes");
          reader.outputUnsupportedFormat();
          return;
        }
      }
      pesReader.consume(data, flags);
    }
  }
}
