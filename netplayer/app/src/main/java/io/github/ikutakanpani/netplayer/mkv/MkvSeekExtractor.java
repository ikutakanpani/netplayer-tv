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
package io.github.ikutakanpani.netplayer.mkv;

import android.util.Log;
import androidx.media3.common.C;
import androidx.media3.common.ParserException;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.SniffFailure;
import androidx.media3.extractor.TrackOutput;
import java.io.IOException;
import java.util.List;

/**
 * MKV の読み手（{@link LenientMatroskaExtractor}）を包み、シークの索引（Cues）まわりの 3 つを足す（仕様書 7.10 節）。
 *
 * <p><b>M1. 末尾の目次から索引の場所を読む。</b> 先頭の目次（SeekHead）が「末尾のもう 1 つの目次」だけを指している
 * ファイルで、(1) 読み始めに、ファイルの先頭を覗いて、先頭の目次を調べる。索引の場所が書いてあるか、ほかの目次を
 * 指していなければ、何もしない。(2) ほかの目次だけを指しているときは、その場所へ読む位置を移してもらい、そこにある
 * 目次から索引の場所を読む。(3) 読む位置を先頭に戻してもらい、あとは MKV の読み手に任せる。
 *
 * <p><b>M3. 索引のないファイルで、おおよその位置へシークする。</b> MKV の読み手が「シークできない」と出したとき
 * （索引がない）、長さとファイルの大きさが分かっていれば、「時刻の割合 = 位置の割合」とみなすシークの表に差し替える。
 * シークのあとは、渡された位置から先へ、次の Cluster（映像と音声のまとまり。先頭に時刻が書いてある）の始まりを
 * 探し、そこから MKV の読み手に読ませる。着いた Cluster の時刻が目標から離れていれば、着いた所と目標の差から位置を
 * 見積もり直して、数回だけ移り直す（目標の手前 5 秒以内に着けば、そこで決める）。決めた所が目標より手前なら、
 * Media3 が目標まで読み飛ばす。後ろなら、そこから再生が始まる（目標より先へ飛ぶ）。
 *
 * <p><b>M4. 索引の場所が壊れているファイルを、索引なしとして読み直す。</b> 索引を読みに行った先が索引でないと、
 * MKV の読み手は例外を投げる。シークの表が出る前に例外が出たら、1 回だけ、読み手を作り直し、目次の「索引を指す行」を
 * 無視させて、先頭から読み直す（M3 のシークになる）。
 *
 * <p>どの段でも、形が予想と違えば何もせずに先へ進む（元の読み手と同じ結果になる）。
 */
final class MkvSeekExtractor implements Extractor {

  private static final String TAG = "NetPlayer";

  private static final int ID_EBML = 0x1A45DFA3;
  private static final int ID_SEGMENT = 0x18538067;
  private static final int ID_VOID = 0xEC;
  private static final int ID_CRC32 = 0xBF;
  private static final int ID_CLUSTER_TIMECODE = 0xE7;
  private static final int ID_CLUSTER_POSITION = 0xA7;
  private static final int ID_CLUSTER_PREV_SIZE = 0xAB;

  /** 目次を覗く長さ。目次は数十〜数百バイト。 */
  private static final int PEEK_BYTES = 4096;

  /** Cluster を探すときに、1 回に覗く長さ。 */
  private static final int SCAN_BYTES = 64 * 1024;
  /** Cluster の見出し（番号 4 + 長さ 最大 8）と、先頭の時刻までを確かめるのに要る長さ。 */
  private static final int CLUSTER_HEAD_BYTES = 40;
  /** Cluster の中身の先頭から、Cluster の見出しの先頭まで戻るときの、最大の長さ（番号 4 + 長さ 最大 8）。 */
  private static final int MAX_CLUSTER_HEADER_BYTES = 12;

  /** 見積もり直して移り直す回数の上限。 */
  private static final int MAX_SEEK_ATTEMPTS = 5;
  /** 着いた所が、目標の手前のこの幅に入っていれば、そこで決める。 */
  private static final long ACCEPT_BEFORE_TARGET_US = 5_000_000;
  /** 見積もり直すとき、目標のこれだけ手前を狙う（行き過ぎると、目標より先から再生が始まるため）。 */
  private static final long AIM_BEFORE_TARGET_US = 2_000_000;
  /** 見積もり直した位置が、いまの位置からこれより近ければ、移り直さない。 */
  private static final long MIN_SEEK_STEP_BYTES = 256 * 1024;

  private static final int STATE_START = 0;
  private static final int STATE_AT_SECOND_SEEK_HEAD = 1;
  private static final int STATE_DONE = 2;

  private static final int RESULT_NONE = Integer.MIN_VALUE;

  private LenientMatroskaExtractor inner;
  private Output output;
  private int state = STATE_START;
  private long secondSeekHeadPosition = -1;

  /** 入力の全体の長さ（分からなければ C.LENGTH_UNSET）。 */
  private long inputLength = C.LENGTH_UNSET;
  /** MKV の読み手がシークの表を出したか。 */
  private boolean seekMapSent;
  /** 索引の場所が壊れていたので、索引を無視して読み直したか（M4）。 */
  private boolean retriedWithoutCues;

  // M3（索引なしのシーク）
  private boolean approximate;
  private long durationUs;
  /** 最初の Cluster の、少し手前の位置（ここから探せば、最初の Cluster が見つかる）。 */
  private long dataStart;
  private boolean needResync;
  private long targetTimeUs;
  private int attempts;
  private boolean acceptNext;
  private long scanStart = -1;
  private long lowPosition = -1;
  private long lowTimeUs;
  private long highPosition = -1;
  private long highTimeUs;

  MkvSeekExtractor(LenientMatroskaExtractor inner) {
    this.inner = inner;
  }

  @Override
  public boolean sniff(ExtractorInput input) throws IOException {
    return inner.sniff(input);
  }

  @Override
  public List<SniffFailure> getSniffFailureDetails() {
    return inner.getSniffFailureDetails();
  }

  @Override
  public void init(ExtractorOutput output) {
    this.output = new Output(output);
    inner.init(this.output);
  }

  @Override
  public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
    inputLength = input.getLength();
    if (state == STATE_START) {
      state = STATE_DONE;
      if (input.getPosition() == 0) {
        long position = findChainedSeekHead(peek(input, PEEK_BYTES));
        input.resetPeekPosition();
        if (position > 0 && (inputLength == C.LENGTH_UNSET || position < inputLength)) {
          state = STATE_AT_SECOND_SEEK_HEAD;
          secondSeekHeadPosition = position;
          seekPosition.position = position;
          return RESULT_SEEK;
        }
      }
    } else if (state == STATE_AT_SECOND_SEEK_HEAD) {
      state = STATE_DONE;
      if (input.getPosition() == secondSeekHeadPosition) {
        long cues = findCuesEntry(peek(input, PEEK_BYTES));
        input.resetPeekPosition();
        if (cues >= 0) {
          inner.setChainedCuesPosition(cues);
        }
      }
      if (input.getPosition() != 0) {
        seekPosition.position = 0;
        return RESULT_SEEK;
      }
    }
    if (needResync) {
      int result = resync(input, seekPosition);
      if (result != RESULT_NONE) {
        return result;
      }
    }
    try {
      return inner.read(input, seekPosition);
    } catch (ParserException | RuntimeException e) {
      if (seekMapSent || retriedWithoutCues || !inner.sawCuesEntry()) {
        throw e;
      }
      // M4: 索引を読みに行った先が壊れている。索引を無視する読み手に作り直して、先頭から読み直す
      Log.i(TAG, "mkv: index is unreadable, retrying without it (" + e.getClass().getSimpleName() + ")");
      retriedWithoutCues = true;
      inner.release();
      inner = new LenientMatroskaExtractor();
      inner.setIgnoreCues();
      inner.init(output);
      seekPosition.position = 0;
      return RESULT_SEEK;
    }
  }

  @Override
  public void seek(long position, long timeUs) {
    inner.seek(position, timeUs);
    if (approximate) {
      needResync = true;
      targetTimeUs = timeUs;
      attempts = 0;
      acceptNext = false;
      scanStart = -1;
      lowPosition = -1;
      highPosition = -1;
    }
  }

  @Override
  public void release() {
    inner.release();
  }

  @Override
  public Extractor getUnderlyingImplementation() {
    return inner;
  }

  /**
   * いまの位置から先へ、次の Cluster の始まりを探す。見つけたら、時刻が目標に近いかを見て、そこから読ませるか、
   * 位置を見積もり直して移り直す。
   *
   * @return RESULT_NONE（Cluster の始まりに着いた。MKV の読み手に読ませる）、RESULT_CONTINUE（まだ探している）、
   *     RESULT_SEEK（移り直す）
   */
  private int resync(ExtractorInput input, PositionHolder seekPosition) throws IOException {
    if (scanStart < 0) {
      scanStart = input.getPosition();
    }
    byte[] chunk = peek(input, SCAN_BYTES);
    input.resetPeekPosition();
    boolean atEnd = chunk.length < SCAN_BYTES;
    int found = findCluster(chunk, atEnd);
    if (found < 0) {
      if (!atEnd) {
        input.skipFully(chunk.length - CLUSTER_HEAD_BYTES);
        return RESULT_CONTINUE;
      }
      // 終わりまで Cluster がなかった。行き過ぎ。ここを上の限りにして、手前を狙い直す
      attempts++;
      if (!acceptNext && attempts < MAX_SEEK_ATTEMPTS && scanStart > dataStart) {
        highPosition = scanStart;
        highTimeUs = durationUs;
        long next = lowPosition >= 0 ? lowPosition : estimate(scanStart, durationUs);
        acceptNext = lowPosition >= 0;
        return seekTo(next, seekPosition);
      }
      needResync = false;
      return RESULT_NONE;
    }
    long clusterPosition = input.getPosition() + found;
    long landedUs = clusterTimeUs(chunk, found, inner.timecodeScaleNs());
    if (!acceptNext && landedUs != C.TIME_UNSET) {
      attempts++;
      long before = targetTimeUs - landedUs;
      boolean good = before >= 0 && before <= ACCEPT_BEFORE_TARGET_US;
      if (!good && attempts < MAX_SEEK_ATTEMPTS) {
        if (before >= 0) {
          lowPosition = clusterPosition;
          lowTimeUs = landedUs;
        } else if (clusterPosition == highPosition && lowPosition >= 0) {
          // 目標より後ろの同じ Cluster に、また着いた。目標は、手前の Cluster とこの Cluster の間にある。手前で決める
          acceptNext = true;
          return seekTo(lowPosition, seekPosition);
        } else {
          highPosition = clusterPosition;
          highTimeUs = landedUs;
        }
        long next = estimate(clusterPosition, landedUs);
        if (Math.abs(next - clusterPosition) >= MIN_SEEK_STEP_BYTES) {
          return seekTo(next, seekPosition);
        }
        if (before < 0 && lowPosition >= 0) {
          acceptNext = true;
          return seekTo(lowPosition, seekPosition);
        }
      }
    }
    Log.i(
        TAG,
        "mkv seek without index: target " + targetTimeUs / 1000 + " ms, landed "
            + (landedUs == C.TIME_UNSET ? "?" : String.valueOf(landedUs / 1000)) + " ms, moves " + attempts);
    input.skipFully(found);
    needResync = false;
    return RESULT_NONE;
  }

  private int seekTo(long position, PositionHolder seekPosition) {
    scanStart = -1;
    seekPosition.position = position;
    return RESULT_SEEK;
  }

  /** 着いた所（位置と時刻）と目標の差から、次に狙う位置を見積もる。 */
  private long estimate(long position, long timeUs) {
    long aimUs = Math.max(0, targetTimeUs - AIM_BEFORE_TARGET_US);
    long next;
    if (lowPosition >= 0 && highPosition >= 0 && highTimeUs > lowTimeUs) {
      // 手前と後ろの両方が分かっている。その間を、時刻の割合で分ける
      double fraction = (double) (aimUs - lowTimeUs) / (highTimeUs - lowTimeUs);
      next = lowPosition + (long) (fraction * (highPosition - lowPosition));
    } else {
      // 全体の平均の速さで、差の分だけ動かす
      next = position + (long) ((double) (aimUs - timeUs) / durationUs * (inputLength - dataStart));
    }
    if (lowPosition >= 0) {
      next = Math.max(next, lowPosition);
    }
    if (highPosition >= 0) {
      next = Math.min(next, highPosition - 1);
    }
    return Math.max(dataStart, Math.min(next, inputLength - 1));
  }

  /**
   * 並びの中から、Cluster の始まりを探す。番号（1F 43 B6 75）、長さ、その次に Cluster の先頭に来る要素
   * （時刻、検査の値、位置、前の大きさ）が続く所だけを、始まりとみなす（映像のデータの中の、たまたま同じ並びを避ける）。
   *
   * @param atEnd 並びが入力の終わりまで届いているか（届いていなければ、見出しの全体が入る所だけを見る）
   * @return 始まりの位置（並びの中での位置）。なければ -1
   */
  static int findCluster(byte[] data, boolean atEnd) {
    int last = data.length - (atEnd ? 7 : CLUSTER_HEAD_BYTES);
    for (int i = 0; i <= last; i++) {
      if (data[i] != 0x1F || data[i + 1] != 0x43 || data[i + 2] != (byte) 0xB6 || data[i + 3] != 0x75) {
        continue;
      }
      int sizeLength = Integer.numberOfLeadingZeros(data[i + 4] & 0xFF) - 24 + 1;
      if (sizeLength > 8 || i + 4 + sizeLength >= data.length) {
        continue;
      }
      int child = data[i + 4 + sizeLength] & 0xFF;
      if (child == ID_CLUSTER_TIMECODE || child == ID_CRC32
          || child == ID_CLUSTER_POSITION || child == ID_CLUSTER_PREV_SIZE) {
        return i;
      }
    }
    return -1;
  }

  /** Cluster の先頭に書いてある時刻（マイクロ秒）。読めなければ C.TIME_UNSET。 */
  static long clusterTimeUs(byte[] data, int cluster, long timecodeScaleNs) {
    int sizeLength = Integer.numberOfLeadingZeros(data[cluster + 4] & 0xFF) - 24 + 1;
    int p = cluster + 4 + sizeLength;
    // 時刻の前に、小さな要素（検査の値、位置、前の大きさ）が来ることがある。番号も長さも 1 バイト
    for (int n = 0; n < 4 && p + 2 <= data.length; n++) {
      int id = data[p] & 0xFF;
      int sizeByte = data[p + 1] & 0xFF;
      if ((sizeByte & 0x80) == 0) {
        return C.TIME_UNSET; // 長さが 2 バイト以上の要素は、ここには来ない
      }
      int size = sizeByte & 0x7F;
      if (size > 8 || p + 2 + size > data.length) {
        return C.TIME_UNSET;
      }
      if (id == ID_CLUSTER_TIMECODE) {
        long value = 0;
        for (int i = 0; i < size; i++) {
          value = (value << 8) | (data[p + 2 + i] & 0xFF);
        }
        return value * timecodeScaleNs / 1000;
      }
      if (id != ID_CRC32 && id != ID_CLUSTER_POSITION && id != ID_CLUSTER_PREV_SIZE) {
        return C.TIME_UNSET;
      }
      p += 2 + size;
    }
    return C.TIME_UNSET;
  }

  /** MKV の読み手の出力を包む。シークの表だけを見て、索引がなければ、おおよそのシークの表に差し替える（M3）。 */
  private final class Output implements ExtractorOutput {
    private final ExtractorOutput delegate;

    Output(ExtractorOutput delegate) {
      this.delegate = delegate;
    }

    @Override
    public TrackOutput track(int id, @C.TrackType int type) {
      return delegate.track(id, type);
    }

    @Override
    public void endTracks() {
      delegate.endTracks();
    }

    @Override
    public void seekMap(SeekMap seekMap) {
      seekMapSent = true;
      long duration = seekMap.getDurationUs();
      long firstCluster = inner.firstClusterContentPosition();
      if (!seekMap.isSeekable() && duration != C.TIME_UNSET && duration > 0
          && inputLength != C.LENGTH_UNSET && firstCluster >= 0 && firstCluster < inputLength) {
        approximate = true;
        durationUs = duration;
        dataStart = Math.max(0, firstCluster - MAX_CLUSTER_HEADER_BYTES);
        Log.i(TAG, "mkv: no index, seeking by position");
        delegate.seekMap(new ApproximateSeekMap());
      } else {
        delegate.seekMap(seekMap);
      }
    }
  }

  /** 「時刻の割合 = 位置の割合」とみなすシークの表。 */
  private final class ApproximateSeekMap implements SeekMap {
    @Override
    public boolean isSeekable() {
      return true;
    }

    @Override
    public long getDurationUs() {
      return durationUs;
    }

    @Override
    public SeekPoints getSeekPoints(long timeUs) {
      long clamped = Math.max(0, Math.min(timeUs, durationUs));
      long position = dataStart + (long) ((double) clamped / durationUs * (inputLength - dataStart));
      position = Math.max(dataStart, Math.min(position, inputLength - 1));
      return new SeekPoints(new SeekPoint(timeUs, position));
    }
  }

  /** いまの位置から、読めるだけ（最大 limit バイト）を覗く。覗いた分は、呼び出し側が resetPeekPosition で戻す。 */
  private static byte[] peek(ExtractorInput input, int limit) throws IOException {
    byte[] buffer = new byte[limit];
    int filled = 0;
    while (filled < buffer.length) {
      int count = input.peek(buffer, filled, buffer.length - filled);
      if (count == C.RESULT_END_OF_INPUT) {
        break;
      }
      filled += count;
    }
    if (filled == buffer.length) {
      return buffer;
    }
    byte[] part = new byte[filled];
    System.arraycopy(buffer, 0, part, 0, filled);
    return part;
  }

  /**
   * ファイルの先頭の並びから、先頭の目次を調べる。目次に索引の場所がなく、ほかの目次の場所があるときだけ、その場所
   * （ファイルの先頭からの位置）を返す。ほかは -1。
   */
  static long findChainedSeekHead(byte[] data) {
    Cursor c = new Cursor(data);
    if (!c.readElement() || c.id != ID_EBML || !c.skipContent()) {
      return -1;
    }
    if (!c.readElement() || c.id != ID_SEGMENT) {
      return -1;
    }
    long segmentContentPosition = c.position;
    while (c.readElement()) {
      if (c.id == ID_VOID || c.id == ID_CRC32) {
        if (!c.skipContent()) {
          return -1;
        }
      } else if (c.id == LenientMatroskaExtractor.ID_SEEK_HEAD) {
        long[] found = readSeekHead(c);
        if (found == null || found[0] >= 0 || found[1] < 0) {
          return -1;
        }
        return segmentContentPosition + found[1];
      } else {
        return -1;
      }
    }
    return -1;
  }

  /** 目次の並びから、索引の場所（Segment の中身の先頭からの位置）を返す。なければ -1。 */
  static long findCuesEntry(byte[] data) {
    Cursor c = new Cursor(data);
    if (!c.readElement() || c.id != LenientMatroskaExtractor.ID_SEEK_HEAD) {
      return -1;
    }
    long[] found = readSeekHead(c);
    return found == null ? -1 : found[0];
  }

  /** 目次の中身を読む。返すのは {索引の場所, ほかの目次の場所}（なければ -1）。全部が手元になければ null。 */
  private static long[] readSeekHead(Cursor c) {
    if (c.size < 0 || c.position + c.size > c.data.length) {
      return null;
    }
    int end = (int) (c.position + c.size);
    long cues = -1;
    long seekHead = -1;
    while (c.position < end && c.readElement()) {
      if (c.id != LenientMatroskaExtractor.ID_SEEK) {
        if (!c.skipContent()) {
          return null;
        }
        continue;
      }
      if (c.size < 0 || c.position + c.size > end) {
        return null;
      }
      int entryEnd = (int) (c.position + c.size);
      long entryId = -1;
      long entryPosition = -1;
      while (c.position < entryEnd && c.readElement()) {
        if (c.size < 0 || c.size > 8 || c.position + c.size > entryEnd) {
          return null;
        }
        long value = 0;
        for (int i = 0; i < c.size; i++) {
          value = (value << 8) | (c.data[c.position + i] & 0xFF);
        }
        if (c.id == LenientMatroskaExtractor.ID_SEEK_ID) {
          entryId = value;
        } else if (c.id == LenientMatroskaExtractor.ID_SEEK_POSITION) {
          entryPosition = value;
        }
        c.position += (int) c.size;
      }
      if (entryPosition >= 0) {
        if (entryId == (LenientMatroskaExtractor.ID_CUES & 0xFFFFFFFFL) && cues < 0) {
          cues = entryPosition;
        } else if (entryId == (LenientMatroskaExtractor.ID_SEEK_HEAD & 0xFFFFFFFFL) && seekHead < 0) {
          seekHead = entryPosition;
        }
      }
      c.position = entryEnd;
    }
    return new long[] {cues, seekHead};
  }

  /** EBML の要素の見出し（番号と長さ）を順に読む。 */
  private static final class Cursor {
    final byte[] data;
    int position;
    int id;
    /** 中身の長さ。「長さが分からない」は -1。 */
    long size;

    Cursor(byte[] data) {
      this.data = data;
    }

    /** 番号と長さを読み、位置を中身の先頭へ進める。読めなければ false。 */
    boolean readElement() {
      if (position >= data.length) {
        return false;
      }
      int idLength = Integer.numberOfLeadingZeros(data[position] & 0xFF) - 24 + 1;
      if (idLength > 4 || position + idLength >= data.length) {
        return false;
      }
      int value = 0;
      for (int i = 0; i < idLength; i++) {
        value = (value << 8) | (data[position + i] & 0xFF);
      }
      int sizeStart = position + idLength;
      int sizeLength = Integer.numberOfLeadingZeros(data[sizeStart] & 0xFF) - 24 + 1;
      if (sizeLength > 8 || sizeStart + sizeLength > data.length) {
        return false;
      }
      long length = (data[sizeStart] & 0xFF) & (0xFF >> sizeLength);
      boolean allOnes = length == (0xFF >> sizeLength);
      for (int i = 1; i < sizeLength; i++) {
        int b = data[sizeStart + i] & 0xFF;
        length = (length << 8) | b;
        allOnes &= b == 0xFF;
      }
      id = value;
      size = allOnes ? -1 : length;
      position = sizeStart + sizeLength;
      return true;
    }

    /** 中身を飛ばす。手元の並びに収まらなければ false。 */
    boolean skipContent() {
      if (size < 0 || position + size > data.length) {
        return false;
      }
      position += (int) size;
      return true;
    }
  }
}
