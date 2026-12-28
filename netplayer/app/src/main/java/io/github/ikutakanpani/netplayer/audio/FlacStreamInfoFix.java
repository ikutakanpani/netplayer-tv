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
package io.github.ikutakanpani.netplayer.audio;

import android.net.Uri;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SniffFailure;
import androidx.media3.extractor.TrackOutput;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * FLAC の音声の見出し（STREAMINFO）の「全体のサンプル数」を、0（分からない）に書き換える（仕様書 7.5 節）。
 *
 * <p>端末の FLAC のデコーダ（libFLAC）は、見出しに全体のサンプル数が書いてあると、フレームの番号から数えた位置が
 * その数に達した所で「流れの終わり」とみなし、それより先のフレームを復号しない。複数のファイルをつないで作った MKV
 * では、見出しが最初の 1 本分の長さのままで、続きのフレームの番号が 0 から振り直されていることがある。そういう
 * ファイルは、最初の 1 本分の長さの所や、振り直した番号が最初の 1 本分に達した所で、音声が出なくなり、再生が止まる
 * （Media3 が「再生が進まない」と判定して、10 秒後にエラーにする。実機で確認）。
 *
 * <p>全体のサンプル数は、再生には要らない（長さは入れ物から取る）。0 は FLAC の仕様で「分からない」の意味。
 *
 * <p>入れ物を読む部品（Extractor）を包み、トラックの形式が出る所で書き換える。ほかは何も変えない。
 */
public final class FlacStreamInfoFix {

  private FlacStreamInfoFix() {}

  /** 入れ物を読む部品を作る口を包む。 */
  public static ExtractorsFactory wrap(ExtractorsFactory factory) {
    return new ExtractorsFactory() {
      @Override
      public Extractor[] createExtractors() {
        return wrapAll(factory.createExtractors());
      }

      @Override
      public Extractor[] createExtractors(Uri uri, Map<String, List<String>> responseHeaders) {
        return wrapAll(factory.createExtractors(uri, responseHeaders));
      }
    };
  }

  private static Extractor[] wrapAll(Extractor[] extractors) {
    Extractor[] wrapped = new Extractor[extractors.length];
    for (int i = 0; i < extractors.length; i++) {
      wrapped[i] = new FixingExtractor(extractors[i]);
    }
    return wrapped;
  }

  /**
   * FLAC の形式なら、見出しの全体のサンプル数を 0 にした形式を返す。ほかの形式、見出しが読めない形式は、そのまま返す。
   *
   * <p>見出しの形: "fLaC"（4 バイト）、ブロックの見出し（4 バイト。種類 0 = STREAMINFO、長さ 34）、STREAMINFO（34 バイト）。
   * 全体のサンプル数は 36 ビットで、STREAMINFO の 13 バイト目の下位 4 ビットと、14〜17 バイト目。
   */
  static Format fix(Format format) {
    if (!MimeTypes.AUDIO_FLAC.equals(format.sampleMimeType) || format.initializationData.isEmpty()) {
      return format;
    }
    byte[] data = format.initializationData.get(0);
    if (data.length < 42
        || data[0] != 'f' || data[1] != 'L' || data[2] != 'a' || data[3] != 'C'
        || (data[4] & 0x7F) != 0
        || data[5] != 0 || data[6] != 0 || data[7] != 34) {
      return format;
    }
    int streamInfo = 8;
    boolean known = (data[streamInfo + 13] & 0x0F) != 0;
    for (int i = 14; i <= 17; i++) {
      known |= data[streamInfo + i] != 0;
    }
    if (!known) {
      return format;
    }
    byte[] patched = data.clone();
    patched[streamInfo + 13] &= (byte) 0xF0;
    for (int i = 14; i <= 17; i++) {
      patched[streamInfo + i] = 0;
    }
    List<byte[]> initializationData = new ArrayList<>(format.initializationData);
    initializationData.set(0, patched);
    return format.buildUpon().setInitializationData(initializationData).build();
  }

  private static final class FixingExtractor implements Extractor {
    private final Extractor inner;

    FixingExtractor(Extractor inner) {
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
      inner.init(new FixingOutput(output));
    }

    @Override
    public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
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
      return inner.getUnderlyingImplementation();
    }
  }

  private static final class FixingOutput implements ExtractorOutput {
    private final ExtractorOutput inner;

    FixingOutput(ExtractorOutput inner) {
      this.inner = inner;
    }

    @Override
    public TrackOutput track(int id, @C.TrackType int type) {
      TrackOutput track = inner.track(id, type);
      // 音声のトラックだけを包む（映像の読み書きに、余分な 1 段を足さない）
      return type == C.TRACK_TYPE_AUDIO ? new FixingTrack(track) : track;
    }

    @Override
    public void endTracks() {
      inner.endTracks();
    }

    @Override
    public void seekMap(SeekMap seekMap) {
      inner.seekMap(seekMap);
    }
  }

  private static final class FixingTrack implements TrackOutput {
    private final TrackOutput inner;

    FixingTrack(TrackOutput inner) {
      this.inner = inner;
    }

    @Override
    public void durationUs(long durationUs) {
      inner.durationUs(durationUs);
    }

    @Override
    public void format(Format format) {
      inner.format(fix(format));
    }

    @Override
    public int sampleData(DataReader input, int length, boolean allowEndOfInput) throws IOException {
      return inner.sampleData(input, length, allowEndOfInput);
    }

    @Override
    public void sampleData(ParsableByteArray data, int length) {
      inner.sampleData(data, length);
    }

    @Override
    public int sampleData(
        DataReader input, int length, boolean allowEndOfInput, @SampleDataPart int sampleDataPart)
        throws IOException {
      return inner.sampleData(input, length, allowEndOfInput, sampleDataPart);
    }

    @Override
    public void sampleData(ParsableByteArray data, int length, @SampleDataPart int sampleDataPart) {
      inner.sampleData(data, length, sampleDataPart);
    }

    @Override
    public void sampleMetadata(
        long timeUs,
        @C.BufferFlags int flags,
        int size,
        int offset,
        @Nullable CryptoData cryptoData) {
      inner.sampleMetadata(timeUs, flags, size, offset, cryptoData);
    }
  }
}
