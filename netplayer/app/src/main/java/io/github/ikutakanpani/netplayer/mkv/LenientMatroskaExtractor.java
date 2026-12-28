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

import android.net.Uri;
import androidx.media3.common.DataReader;
import androidx.media3.common.ParserException;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Media3 の MKV の読み手に、2 つの直しを足したもの（仕様書 7.10 節）。索引のないファイルのシーク（M3）と、索引の
 * 場所が壊れているファイルの読み直し（M4）に要る値（最初の Cluster の位置、時刻の単位）も、ここで拾う。
 *
 * <p><b>1. 読めない形で圧縮されたトラックを読み飛ばす。</b> Media3 の MKV の読み手は、トラックの中身の圧縮のうち
 * 「先頭のバイトの省略」（ContentCompAlgo = 3）だけを読める。ファイルに、ほかの圧縮の種類（zlib = 0 など）、0 でない圧縮の
 * 順番、「ブロックの中身」でない範囲が<b>書いてある</b>と、例外を投げて、ファイルごと読むのをやめる。ここでは、そういう
 * トラックを「対応していないコーデック」として扱わせる。Media3 は対応していないコーデックのトラックを登録せず、その
 * トラックのブロックを読み飛ばす。ほかのトラックは、標準の読み手と同じに読む。
 *
 * <p>mkvmerge が字幕（PGS、ASS）を zlib で圧縮したファイルは、圧縮の種類を省略して書いてある（省略 = zlib）。この形は
 * Media3 が例外を投げないので、ここでも何もしない（PGS は Media3 の字幕の読み手が展開する。字幕は表示しない。仕様書 4.5 節）。
 * 圧縮の種類が書いてあるファイルは、手元に実物がなく、この読み飛ばしは実物では確かめていない。
 *
 * <p><b>2. 先頭の目次が「末尾の目次」だけを指しているファイルで、シークの索引の場所を教える。</b> 先頭の目次（SeekHead）に
 * シークの索引（Cues）の場所がなく、末尾にあるもう 1 つの目次の場所だけが書いてあるファイルがある。Media3 は先頭の目次
 * しか見ないので、索引がないものとして扱い、シークできないファイルになる（早送りと巻き戻しが効かない。実機で確認）。
 * 末尾の目次から索引の場所を読むのは {@link MkvSeekExtractor} で、ここでは、先頭の目次の「目次を指す行」を
 * 「索引を指す行」に読み替えて、Media3 の標準の流れ（索引を読みに行って戻る）に乗せる。
 */
public final class LenientMatroskaExtractor extends MatroskaExtractor {

  // Matroska の要素の番号（Media3 の側の定数は外から見えない）
  static final int ID_SEEK_HEAD = 0x114D9B74;
  static final int ID_SEEK = 0x4DBB;
  static final int ID_SEEK_ID = 0x53AB;
  static final int ID_SEEK_POSITION = 0x53AC;
  static final int ID_CUES = 0x1C53BB6B;
  private static final int ID_TRACK_ENTRY = 0xAE;
  private static final int ID_CLUSTER = 0x1F43B675;
  private static final int ID_TIMECODE_SCALE = 0x2AD7B1;
  private static final int ID_CONTENT_ENCODING_ORDER = 0x5031;
  private static final int ID_CONTENT_ENCODING_SCOPE = 0x5032;
  private static final int ID_CONTENT_COMPRESSION_ALGORITHM = 0x4254;

  /** Media3 が知らないコーデックの名前。この名前のトラックは登録されない。 */
  private static final String SKIPPED_CODEC_ID = "X_NETPLAYER/SKIPPED";

  /** いま読んでいるトラックが、読めない圧縮かどうか。 */
  private boolean skipCurrentTrack;

  /** 末尾の目次から読んだ、索引の場所（Segment の中身の先頭からの位置）。分からなければ -1。 */
  private long chainedCuesPosition = -1;

  /** いま読んでいる目次の行を、索引を指す行に読み替えたかどうか。 */
  private boolean currentSeekEntryReplaced;

  /** 目次の「索引を指す行」を無視するか（索引の場所が壊れているファイルの読み直し）。 */
  private boolean ignoreCues;
  /** 目次に「索引を指す行」があったか（読み替えたものを含む）。 */
  private boolean sawCuesEntry;
  /** 最初の Cluster の中身の位置。まだ着いていなければ -1。 */
  private long firstClusterContentPosition = -1;
  /** 時刻の単位（ナノ秒）。書いてなければ 100 万（1 ミリ秒）。 */
  private long timecodeScaleNs = 1_000_000;

  public LenientMatroskaExtractor() {
    // Media3 の DefaultExtractorsFactory が既定で作るものと同じ引数
    super(new DefaultSubtitleParserFactory(), /* flags= */ 0);
  }

  /** 入れ物を読む部品を作る口を包み、標準の MKV の読み手を、この読み手に置き換える。 */
  public static ExtractorsFactory wrap(ExtractorsFactory factory) {
    return new ExtractorsFactory() {
      @Override
      public Extractor[] createExtractors() {
        return replace(factory.createExtractors());
      }

      @Override
      public Extractor[] createExtractors(Uri uri, Map<String, List<String>> responseHeaders) {
        return replace(factory.createExtractors(uri, responseHeaders));
      }
    };
  }

  private static Extractor[] replace(Extractor[] extractors) {
    for (int i = 0; i < extractors.length; i++) {
      if (extractors[i].getClass() == MatroskaExtractor.class) {
        extractors[i] = new MkvSeekExtractor(new LenientMatroskaExtractor());
      }
    }
    return extractors;
  }

  /** 末尾の目次から読んだ索引の場所を渡す。先頭から読み直す前に呼ぶ。 */
  void setChainedCuesPosition(long positionInSegment) {
    chainedCuesPosition = positionInSegment;
  }

  /** 目次の「索引を指す行」を無視させる。先頭から読み直す前に呼ぶ。 */
  void setIgnoreCues() {
    ignoreCues = true;
  }

  boolean sawCuesEntry() {
    return sawCuesEntry;
  }

  long firstClusterContentPosition() {
    return firstClusterContentPosition;
  }

  long timecodeScaleNs() {
    return timecodeScaleNs;
  }

  @Override
  protected void startMasterElement(int id, long contentPosition, long contentSize)
      throws ParserException {
    if (id == ID_TRACK_ENTRY) {
      skipCurrentTrack = false;
    } else if (id == ID_SEEK) {
      currentSeekEntryReplaced = false;
    } else if (id == ID_CLUSTER && firstClusterContentPosition < 0) {
      firstClusterContentPosition = contentPosition;
    }
    super.startMasterElement(id, contentPosition, contentSize);
  }

  @Override
  protected void integerElement(int id, long value) throws ParserException {
    // Media3 が例外を投げる値は、渡さずに、このトラックを読み飛ばす印を付ける
    boolean unreadable =
        (id == ID_CONTENT_COMPRESSION_ALGORITHM && value != 3)
            || (id == ID_CONTENT_ENCODING_ORDER && value != 0)
            || (id == ID_CONTENT_ENCODING_SCOPE && value != 1);
    if (unreadable) {
      skipCurrentTrack = true;
      return;
    }
    if (id == ID_TIMECODE_SCALE && value > 0) {
      timecodeScaleNs = value;
    }
    super.integerElement(id, value);
  }

  @Override
  protected void binaryElement(int id, int contentSize, ExtractorInput input) throws IOException {
    if (id != ID_SEEK_ID || contentSize < 1 || contentSize > 4) {
      super.binaryElement(id, contentSize, input);
      return;
    }
    // 目次の行が指す要素の番号を先に読む。末尾の目次から索引の場所が分かっているときは、「目次」を指す行を、
    // 「索引」を指す行として渡す。索引を無視するときは、「索引」を指す行を、Media3 が見ない行にする
    byte[] idBytes = new byte[4];
    input.readFully(idBytes, 4 - contentSize, contentSize);
    int seekId =
        ((idBytes[0] & 0xFF) << 24)
            | ((idBytes[1] & 0xFF) << 16)
            | ((idBytes[2] & 0xFF) << 8)
            | (idBytes[3] & 0xFF);
    if (seekId == ID_CUES) {
      sawCuesEntry = true;
      if (ignoreCues) {
        // Media3 が見ない番号（詰め物）に替える。索引は読みに行かなくなる
        idBytes = new byte[] {0, 0, 0, (byte) 0xEC};
      }
    } else if (seekId == ID_SEEK_HEAD && chainedCuesPosition >= 0) {
      idBytes = new byte[] {0x1C, 0x53, (byte) 0xBB, 0x6B};
      currentSeekEntryReplaced = true;
      sawCuesEntry = true;
    }
    super.binaryElement(id, 4, new DefaultExtractorInput(new ArrayReader(idBytes), 0, 4));
  }

  @Override
  protected void endMasterElement(int id) throws ParserException {
    if (id == ID_TRACK_ENTRY && skipCurrentTrack) {
      skipCurrentTrack = false;
      getCurrentTrack(id).codecId = SKIPPED_CODEC_ID;
    } else if (id == ID_SEEK && currentSeekEntryReplaced) {
      // 場所も、索引の場所に差し替える（番号と場所のどちらが先に書いてあっても同じになるように、行の終わりで渡す）
      currentSeekEntryReplaced = false;
      super.integerElement(ID_SEEK_POSITION, chainedCuesPosition);
      chainedCuesPosition = -1;
    }
    super.endMasterElement(id);
  }

  /** バイトの並びを、読み手に渡せる形にしたもの。 */
  private static final class ArrayReader implements DataReader {
    private final byte[] data;
    private int position;

    ArrayReader(byte[] data) {
      this.data = data;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) {
      if (position >= data.length) {
        return -1;
      }
      int count = Math.min(length, data.length - position);
      System.arraycopy(data, position, buffer, offset, count);
      position += count;
      return count;
    }
  }
}
