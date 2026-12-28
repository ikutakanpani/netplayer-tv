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

import androidx.media3.common.C;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SniffFailure;
import java.io.IOException;
import java.util.List;

/**
 * 先頭の目次（SeekHead）が「末尾のもう 1 つの目次」だけを指している MKV で、末尾の目次からシークの索引（Cues）の場所を
 * 読んで、MKV の読み手に教える（仕様書 7.10 節）。
 *
 * <p>手順: (1) 読み始めに、ファイルの先頭を覗いて、先頭の目次を調べる。索引の場所が書いてあるか、ほかの目次を指して
 * いなければ、何もしない。(2) ほかの目次だけを指しているときは、その場所へ読む位置を移してもらい、そこにある目次から
 * 索引の場所を読む。(3) 読む位置を先頭に戻してもらい、あとは MKV の読み手に任せる。読む位置の移動は 2 回だけ増える。
 *
 * <p>どの段でも、形が予想と違えば何もせずに先へ進む（元の読み手と同じ結果になる）。
 */
final class ChainedSeekHeadExtractor implements Extractor {

  private static final int ID_EBML = 0x1A45DFA3;
  private static final int ID_SEGMENT = 0x18538067;
  private static final int ID_VOID = 0xEC;
  private static final int ID_CRC32 = 0xBF;

  /** 覗く長さ。目次は数十〜数百バイト。 */
  private static final int PEEK_BYTES = 4096;

  private static final int STATE_START = 0;
  private static final int STATE_AT_SECOND_SEEK_HEAD = 1;
  private static final int STATE_DONE = 2;

  private final LenientMatroskaExtractor inner;
  private int state = STATE_START;
  private long secondSeekHeadPosition = -1;

  ChainedSeekHeadExtractor(LenientMatroskaExtractor inner) {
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
    inner.init(output);
  }

  @Override
  public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
    if (state == STATE_START) {
      state = STATE_DONE;
      if (input.getPosition() == 0) {
        long position = findChainedSeekHead(peek(input));
        input.resetPeekPosition();
        long length = input.getLength();
        if (position > 0 && (length == C.LENGTH_UNSET || position < length)) {
          state = STATE_AT_SECOND_SEEK_HEAD;
          secondSeekHeadPosition = position;
          seekPosition.position = position;
          return RESULT_SEEK;
        }
      }
    } else if (state == STATE_AT_SECOND_SEEK_HEAD) {
      state = STATE_DONE;
      if (input.getPosition() == secondSeekHeadPosition) {
        long cues = findCuesEntry(peek(input));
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
    return inner.read(input, seekPosition);
  }

  @Override
  public void seek(long position, long timeUs) {
    inner.seek(position, timeUs);
  }

  @Override
  public void release() {
    inner.release();
  }

  @Override
  public Extractor getUnderlyingImplementation() {
    return inner;
  }

  /** いまの位置から、読めるだけ（最大 {@link #PEEK_BYTES}）を覗く。読む位置は進めない。 */
  private static byte[] peek(ExtractorInput input) throws IOException {
    byte[] buffer = new byte[PEEK_BYTES];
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
