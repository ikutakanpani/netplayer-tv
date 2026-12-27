// BD の形式の TS（M2TS）の TrueHD（ストリームの種類 0x83）から、AC-3 の中核だけを取り出して出す。
// Media3 にこの読み手はないので、新しく書いた（Media3 のソースを写したものではない）。PES の時刻と長さの
// 読み取りは Media3 の PesReader に、AC-3 のフレームの見出しの読み取りは Media3 の Ac3Util に任せる。
//
// BD の 0x83 の流れには、同じ PID に 2 種類の PES が交互に入っている。どちらも stream_id は 0xFD（拡張）で、
// PES の見出しの拡張にある stream_id_extension で見分ける:
//   0x76: AC-3 の中核（BD のプレーヤーが TrueHD を復号できないときに鳴らす、互換のための音声）
//   0x72: TrueHD のアクセスユニット
// TrueHD（Dolby）はアプリでは復号しない。中核の PES だけを通し、TrueHD の PES は捨てる。中核は、ふつうの
// AC-3 として出すので、端末の AC-3 のデコーダで鳴る。
// 見分けに、中身の先頭（AC-3 の同期語 0B 77）は使わない。TrueHD の中身が偶然その並びで始まることがありうる。
//
// 読み方:
//  1. 外側（このクラス）: TS パケットの中身を PES の始まりごとに見て、見出しから stream_id_extension を読む。
//     0x76 の PES の TS パケットだけを、内側の PesReader へそのまま流す。見出しが最初の TS パケットに
//     収まらないときは、見分けがつくまでためてから、まとめて流す
//  2. 内側（CoreReader）: AC-3 のフレームを 1 つずつ切り出し、1 フレーム = 1 サンプルで出す。
//     Media3 の Ac3Reader をそのまま使わないのは、次の所で止まるから:
//      - 時刻（PTS）のない PES のあとでフレームがそろうと、例外を投げる
//      - 見出しの値が予約値（fscod = 3）や表の外（frmsizecod >= 38）だと、長さが負のサンプルを出したり、
//        配列の範囲の例外を投げたりする
//      - 形式を出す先（トラック）を外から触れないので、中核がないときに非対応の形式を出せない
//
// 止まらないための扱い:
//  - シークと不連続（seek）のあとは、次の PES の始まりまで何も流さない（古い PES の続きを混ぜない）
//  - 見出しが AC-3 として読めないフレームは、その PES ごと捨てる
//  - 時刻がまだ一度も来ていない間のフレームは捨てる。時刻のない PES が途中に来たら、前のフレームから
//    数えた時刻を使う（HdmvDtsReader と同じ考え）
//  - 中核が見つからないまま流れが続いたら（BD の決まりに沿わない作り直し）、非対応の形式（MIME_NO_CORE）を
//    出して、以後は何も読まない。Media3 は、作ったトラックのすべてに形式が出るまで準備を終えないので、
//    何も出さないと、このトラックのせいで再生が始まらない
package io.github.ikutakanpani.netplayer.ts;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.Math.min;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.ParsableBitArray;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.extractor.Ac3Util;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.PesReader;
import androidx.media3.extractor.ts.TsPayloadReader;

/** BD の形式の TS の TrueHD の流れから、AC-3 の中核だけを読んで出す。 */
@UnstableApi
public final class HdmvTrueHdCoreReader implements TsPayloadReader {

  /**
   * 中核として出す AC-3 の形式に付ける印（{@link Format#label}）。ふつうの AC-3 と区別して、画面に
   * 「TrueHD の中核」と出すために付ける。
   */
  public static final String LABEL_TRUEHD_CORE = "TrueHD の中核";

  /**
   * 中核が入っていない TrueHD のトラックに付ける MIME。どのデコーダにも、そのままの出力（パススルー）にも
   * 当たらないので、「非対応の音声」として扱われる。{@link MimeTypes#AUDIO_TRUEHD} を使わないのは、
   * つないだ機器が TrueHD を受けるときに「再生できる」と判定され、サンプルを 1 つも出さないこのトラックが
   * 選ばれて、再生が待ったままになるのを避けるため。
   */
  public static final String MIME_NO_CORE = "audio/x-hdmv-truehd";

  private static final String TAG = "HdmvTrueHdCoreReader";

  /** stream_id_extension を持つ PES の stream_id（extended_stream_id）。 */
  private static final int STREAM_ID_EXTENDED = 0xFD;

  /** AC-3 の中核の PES の stream_id_extension。 */
  private static final int STREAM_ID_EXTENSION_AC3_CORE = 0x76;

  /** PES の見出しのうち、長さが決まっている部分。 */
  private static final int PES_FIXED_HEADER_SIZE = 9;

  /** PES の見出しの最大の長さ（決まっている部分 + PES_header_data_length の最大）。 */
  private static final int PES_HEADER_SIZE_MAX = PES_FIXED_HEADER_SIZE + 255;

  /** 1 つの TS パケットの中身の最大の長さ。 */
  private static final int TS_PAYLOAD_SIZE_MAX = 184;

  // いまの PES の扱い
  /** 見出しが足りず、まだ見分けられない。届いた分をためている。 */
  private static final int PES_UNDECIDED = 0;

  /** 中核。内側へ流す。 */
  private static final int PES_PASSING = 1;

  /** 中核ではない（か、PES の始まりを見ていない）。捨てる。 */
  private static final int PES_DROPPING = 2;

  // 見出しを見分けた結果
  private static final int KIND_NEED_MORE = 0;
  private static final int KIND_CORE = 1;
  private static final int KIND_OTHER = 2;

  /**
   * 中核の形式が出ないまま、これを超える数の PES が来たら、中核はないとみなす。実物の BD の流れでは、
   * 中核と中核の間の TrueHD の PES は 40 個ほど（32 ミリ秒分）。
   */
  private static final int PES_COUNT_BEFORE_GIVING_UP = 1024;

  /**
   * 中核の形式が出ないまま、これを超えるバイト数が来たら、中核はないとみなす（1 つの PES が大きい流れでも、
   * 待ちすぎないため）。実物の BD の流れでは、中核と中核の間は 7KB ほど。
   */
  private static final int BYTES_BEFORE_GIVING_UP = 512 * 1024;

  private final CoreReader coreReader;
  private final PesReader pesReader;

  /** 見分けがつくまでためておく、PES の先頭。 */
  private final byte[] pending = new byte[PES_HEADER_SIZE_MAX + TS_PAYLOAD_SIZE_MAX];

  private final ParsableByteArray pendingData = new ParsableByteArray();
  private int pendingSize;

  /** ためている PES の、最初の TS パケットの旗。 */
  private @Flags int pendingFlags;

  private int pesState;

  /** 中核はないと決めた。以後は何も読まない。 */
  private boolean noCore;

  private int pesCountWithoutFormat;
  private long bytesWithoutFormat;

  /**
   * @param language 言語（PMT の記述子から。なければ null）。
   * @param roleFlags 役割。
   * @param containerMimeType 入れ物の MIME。
   */
  public HdmvTrueHdCoreReader(
      @Nullable String language, @C.RoleFlags int roleFlags, String containerMimeType) {
    coreReader = new CoreReader(language, roleFlags, containerMimeType);
    pesReader = new PesReader(coreReader);
    pesState = PES_DROPPING;
  }

  @Override
  public void init(
      TimestampAdjuster timestampAdjuster,
      ExtractorOutput extractorOutput,
      TrackIdGenerator idGenerator) {
    // トラックは内側の読み手（CoreReader）が作る
    pesReader.init(timestampAdjuster, extractorOutput, idGenerator);
  }

  @Override
  public void seek() {
    // 古い PES の続きは流さない。次の PES の始まりで、見出しから見分け直す
    pesState = PES_DROPPING;
    pendingSize = 0;
    pesReader.seek();
  }

  @Override
  public void consume(ParsableByteArray data, @Flags int flags) throws ParserException {
    // 読まなかった分は、呼び出し側（TsExtractor）が TS パケットの終わりまで飛ばす
    if (noCore) {
      return;
    }
    boolean pesStart = (flags & FLAG_PAYLOAD_UNIT_START_INDICATOR) != 0;
    if (!coreReader.hasFormat()) {
      if (pesStart) {
        pesCountWithoutFormat++;
      }
      bytesWithoutFormat += data.bytesLeft();
      if (pesCountWithoutFormat > PES_COUNT_BEFORE_GIVING_UP
          || bytesWithoutFormat > BYTES_BEFORE_GIVING_UP) {
        Log.w(
            TAG,
            "no AC-3 core in " + pesCountWithoutFormat + " PES packets, " + bytesWithoutFormat
                + " bytes");
        noCore = true;
        pesState = PES_DROPPING;
        pendingSize = 0;
        coreReader.outputNoCoreFormat();
        return;
      }
    }
    if (pesStart) {
      pesState = PES_UNDECIDED;
      pendingSize = 0;
      pendingFlags = flags;
    }
    if (pesState == PES_DROPPING) {
      return;
    }
    if (pesState == PES_PASSING) {
      pesReader.consume(data, flags);
      return;
    }

    // まだ見分けていない PES
    if (pesStart) {
      // ふつうは、最初の TS パケットに見出しが収まっている。ためずに、その場で見分ける。
      // その場で見分けるのは、PES の最初の TS パケットだけ。2 個目からは、必ず下の「ためる」ほうを通す
      // （最初の TS パケットの中身が 0 バイトだと、ためた量は 0 のままで 2 個目が来る。それをここで流すと、
      // 内側の PesReader に PES の始まりが伝わらない）
      int kind = classifyPes(data.getData(), data.getPosition(), data.bytesLeft());
      if (kind == KIND_CORE) {
        pesState = PES_PASSING;
        pesReader.consume(data, flags);
        return;
      }
      if (kind == KIND_OTHER) {
        pesState = PES_DROPPING;
        return;
      }
    }
    // 見出しが TS パケットをまたいでいる。見分けがつくまでためる。
    // 見分けには、多くても見出しの最大の長さまでしか要らないので、ふつうは入りきる
    int length = data.bytesLeft();
    if (length > pending.length - pendingSize) {
      pesState = PES_DROPPING;
      pendingSize = 0;
      return;
    }
    data.readBytes(pending, pendingSize, length);
    pendingSize += length;
    int kind = classifyPes(pending, 0, pendingSize);
    if (kind == KIND_NEED_MORE) {
      return;
    }
    if (kind == KIND_CORE) {
      // ためた分を、PES の始まりとしてまとめて流す。続きの TS パケットは、そのまま流す
      pesState = PES_PASSING;
      pendingData.reset(pending, pendingSize);
      pendingSize = 0;
      pesReader.consume(pendingData, pendingFlags);
      return;
    }
    pesState = PES_DROPPING;
    pendingSize = 0;
  }

  /**
   * PES の先頭（{@code data} の {@code offset} から {@code length} バイト）を見て、AC-3 の中核の PES かどうかを
   * 見分ける。見出しの並びは ISO/IEC 13818-1 の 2.4.3.6 節。
   *
   * @return {@link #KIND_CORE}、{@link #KIND_OTHER}、まだ足りなければ {@link #KIND_NEED_MORE}。
   */
  private static int classifyPes(byte[] data, int offset, int length) {
    if (length < PES_FIXED_HEADER_SIZE) {
      return KIND_NEED_MORE;
    }
    if (data[offset] != 0 || data[offset + 1] != 0 || data[offset + 2] != 1) {
      // PES の始まりではない
      return KIND_OTHER;
    }
    if ((data[offset + 3] & 0xFF) != STREAM_ID_EXTENDED) {
      return KIND_OTHER;
    }
    if ((data[offset + 6] & 0xC0) != 0x80) {
      // MPEG-2 の PES の見出しではない
      return KIND_OTHER;
    }
    int flags = data[offset + 7] & 0xFF;
    if ((flags & 0x01) == 0) {
      // PES_extension_flag がない = stream_id_extension がない
      return KIND_OTHER;
    }
    // 見出しの終わり（PES_header_data_length で決まる）。これより先は、音声の中身
    int headerEnd = PES_FIXED_HEADER_SIZE + (data[offset + 8] & 0xFF);
    // PES の拡張より前にある項目を飛ばす
    int position = PES_FIXED_HEADER_SIZE;
    if ((flags & 0x80) != 0) {
      position += 5; // PTS
    }
    if ((flags & 0x40) != 0) {
      position += 5; // DTS
    }
    if ((flags & 0x20) != 0) {
      position += 6; // ESCR
    }
    if ((flags & 0x10) != 0) {
      position += 3; // ES_rate
    }
    if ((flags & 0x08) != 0) {
      position += 1; // DSM_trick_mode
    }
    if ((flags & 0x04) != 0) {
      position += 1; // additional_copy_info
    }
    if ((flags & 0x02) != 0) {
      position += 2; // previous_PES_packet_CRC
    }
    // PES の拡張の旗
    if (position >= headerEnd) {
      return KIND_OTHER;
    }
    if (length <= position) {
      return KIND_NEED_MORE;
    }
    int extensionFlags = data[offset + position] & 0xFF;
    position++;
    if ((extensionFlags & 0x01) == 0) {
      // PES_extension_flag_2 がない = stream_id_extension がない
      return KIND_OTHER;
    }
    if ((extensionFlags & 0x80) != 0) {
      position += 16; // PES_private_data
    }
    if ((extensionFlags & 0x40) != 0) {
      // pack_header_field: 長さ 1 バイトと、その長さの中身
      if (position >= headerEnd) {
        return KIND_OTHER;
      }
      if (length <= position) {
        return KIND_NEED_MORE;
      }
      position += 1 + (data[offset + position] & 0xFF);
    }
    if ((extensionFlags & 0x20) != 0) {
      position += 2; // program_packet_sequence_counter
    }
    if ((extensionFlags & 0x10) != 0) {
      position += 2; // P-STD_buffer
    }
    // 印(1) PES_extension_field_length(7)、続いて stream_id_extension_flag(1) stream_id_extension(7)
    if (position + 1 >= headerEnd) {
      return KIND_OTHER;
    }
    if (length <= position + 1) {
      return KIND_NEED_MORE;
    }
    int fieldLength = data[offset + position] & 0x7F;
    int idByte = data[offset + position + 1] & 0xFF;
    if (fieldLength < 1 || (idByte & 0x80) != 0) {
      // stream_id_extension_flag が 1 のときは、stream_id_extension は入っていない
      return KIND_OTHER;
    }
    return (idByte & 0x7F) == STREAM_ID_EXTENSION_AC3_CORE ? KIND_CORE : KIND_OTHER;
  }

  /** 中核の PES の中身（AC-3 の流れ）を読み、1 フレームを 1 つのサンプルにして出す。 */
  private static final class CoreReader implements ElementaryStreamReader {

    /** 次の PES の始まりまで読み捨てる。 */
    private static final int STATE_SKIPPING = 0;

    private static final int STATE_READING_HEADER = 1;
    private static final int STATE_READING_BODY = 2;

    /** フレームの先頭のうち、形式と長さを読むのに使う長さ（AC-3 の見出しは、長くても 8 バイトに収まる）。 */
    private static final int HEADER_SIZE = 16;

    /** AC-3 の 1 フレームの最大の長さ（32kHz・640kbps のとき）。 */
    private static final int FRAME_SIZE_MAX = 3840;

    /** AC-3 として読む bsid の上限。これより大きいものは E-AC-3 で、BD の中核にはない。 */
    private static final int BSID_MAX = 10;

    @Nullable private final String language;
    private final @C.RoleFlags int roleFlags;
    private final String containerMimeType;

    /** いま読んでいるフレーム。そろってから、まとめて出力へ書く（読みかけを出力に残さない）。 */
    private final byte[] frame = new byte[FRAME_SIZE_MAX];

    private final ParsableByteArray frameData = new ParsableByteArray(frame);
    private final ParsableBitArray headerBits = new ParsableBitArray(frame);

    private String formatId;
    private TrackOutput output;

    private int state;
    private int bytesRead;

    // 形式
    @Nullable private Format format;

    // いま読んでいるフレーム
    private int frameSize;
    private long frameTimeUs;
    private long frameDurationUs;

    // 時刻
    /** 届いたがまだ使っていない PES の時刻。次に始まるフレームに付ける。 */
    private long pesTimeUs;

    /** 前のフレームの時刻に、その長さを足したもの。PES の時刻がないときに使う。 */
    private long nextTimeUs;

    CoreReader(@Nullable String language, @C.RoleFlags int roleFlags, String containerMimeType) {
      this.language = language;
      this.roleFlags = roleFlags;
      this.containerMimeType = containerMimeType;
      state = STATE_SKIPPING;
      frameTimeUs = C.TIME_UNSET;
      pesTimeUs = C.TIME_UNSET;
      nextTimeUs = C.TIME_UNSET;
    }

    /** 形式（中核の AC-3 か、非対応）を出したか。 */
    boolean hasFormat() {
      return format != null;
    }

    /** 中核のない TrueHD として、非対応の形式を出す。 */
    void outputNoCoreFormat() {
      format =
          new Format.Builder()
              .setId(formatId)
              .setContainerMimeType(containerMimeType)
              .setSampleMimeType(MIME_NO_CORE)
              .setLanguage(language)
              .setRoleFlags(roleFlags)
              .build();
      checkNotNull(output).format(format);
    }

    @Override
    public void seek() {
      // 読みかけのフレームは捨て、次の PES の始まりから読み直す。形式は変わらないので、出し直さない
      state = STATE_SKIPPING;
      bytesRead = 0;
      frameTimeUs = C.TIME_UNSET;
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
      // BD の中核の PES は、フレームの先頭から始まり、見出しにその印（data_alignment_indicator）が立っている。
      // 印があれば、読みかけ（前の PES の長さが足りなかった）を捨てて、この PES の先頭をフレームの先頭として
      // 読む。印がなければ、フレームが PES をまたいでいるものとして、続きを読む
      if (state == STATE_SKIPPING || (flags & TsPayloadReader.FLAG_DATA_ALIGNMENT_INDICATOR) != 0) {
        state = STATE_READING_HEADER;
        bytesRead = 0;
      }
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
            if (continueRead(data, HEADER_SIZE)) {
              if (parseHeader()) {
                state = STATE_READING_BODY;
              } else {
                // AC-3 のフレームの先頭ではない。この PES は捨てる。数えてきた時刻も、ここで切れる
                state = STATE_SKIPPING;
                bytesRead = 0;
                pesTimeUs = C.TIME_UNSET;
                nextTimeUs = C.TIME_UNSET;
              }
            }
            break;
          case STATE_READING_BODY:
            if (continueRead(data, frameSize)) {
              // 時刻が決まらないフレームは出さない
              if (frameTimeUs != C.TIME_UNSET) {
                frameData.setPosition(0);
                output.sampleData(frameData, frameSize);
                output.sampleMetadata(
                    frameTimeUs, C.BUFFER_FLAG_KEY_FRAME, frameSize, /* offset= */ 0, null);
              }
              state = STATE_READING_HEADER;
              bytesRead = 0;
            }
            break;
          default:
            throw new IllegalStateException();
        }
      }
    }

    /**
     * {@code source} から {@link #frame} へ、{@code targetLength} バイトになるまで読み足す。
     *
     * @return {@code targetLength} バイトがそろったか。
     */
    private boolean continueRead(ParsableByteArray source, int targetLength) {
      int bytesToRead = min(source.bytesLeft(), targetLength - bytesRead);
      source.readBytes(frame, bytesRead, bytesToRead);
      bytesRead += bytesToRead;
      return bytesRead == targetLength;
    }

    /**
     * {@link #frame} の先頭にあるフレームの見出しを確かめ、長さ・時刻・形式を決める。
     *
     * @return AC-3 のフレームの見出しとして読めたか。
     */
    private boolean parseHeader() {
      // 同期語
      if ((frame[0] & 0xFF) != 0x0B || (frame[1] & 0xFF) != 0x77) {
        return false;
      }
      // bsid（6 バイト目の上位 5 ビット）
      if (((frame[5] & 0xF8) >> 3) > BSID_MAX) {
        return false;
      }
      // 長さ。サンプリング周波数（fscod）か長さ（frmsizecod）の値が表の外なら、未設定が返る。
      // 先にここで確かめるので、下の parseAc3SyncframeInfo が表の外を引くことはない
      int size = Ac3Util.parseAc3SyncframeSize(frame);
      if (size == C.LENGTH_UNSET || size < HEADER_SIZE || size > FRAME_SIZE_MAX) {
        return false;
      }
      headerBits.setPosition(0);
      Ac3Util.SyncFrameInfo info = Ac3Util.parseAc3SyncframeInfo(headerBits);
      if (info.sampleRate <= 0 || info.channelCount <= 0) {
        return false;
      }

      // 形式を左右する値が変わったときだけ、形式を作り直す
      if (format == null
          || info.channelCount != format.channelCount
          || info.sampleRate != format.sampleRate) {
        format =
            new Format.Builder()
                .setId(formatId)
                .setContainerMimeType(containerMimeType)
                .setSampleMimeType(MimeTypes.AUDIO_AC3)
                .setChannelCount(info.channelCount)
                .setSampleRate(info.sampleRate)
                .setLanguage(language)
                .setRoleFlags(roleFlags)
                // AC-3 はビットレートが一定
                .setAverageBitrate(info.bitrate)
                .setPeakBitrate(info.bitrate)
                .setLabel(LABEL_TRUEHD_CORE)
                .build();
        Log.i(
            TAG,
            "format id=" + formatId + " channels=" + info.channelCount + " sampleRate="
                + info.sampleRate + " bitrate=" + info.bitrate);
        output.format(format);
      }

      frameSize = size;
      frameDurationUs = Util.sampleCountToDurationUs(info.sampleCount, info.sampleRate);
      // このフレームの時刻。PES の時刻があればそれを使い、なければ前のフレームから数えた時刻を使う。
      // どちらもない（開始やシークの直後に、時刻のない PES から始まった）なら、このフレームは捨てる
      frameTimeUs = pesTimeUs != C.TIME_UNSET ? pesTimeUs : nextTimeUs;
      pesTimeUs = C.TIME_UNSET;
      nextTimeUs = frameTimeUs != C.TIME_UNSET ? frameTimeUs + frameDurationUs : C.TIME_UNSET;
      return true;
    }
  }
}
