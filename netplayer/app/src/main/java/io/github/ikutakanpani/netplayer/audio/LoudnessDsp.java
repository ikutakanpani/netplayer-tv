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

/**
 * 16 ビットの PCM に、次の 3 つを 1 回でかける（仕様書 7.5 節）。Android の部品に頼らない（開発機でそのまま試せる）。
 *
 * <ol>
 *   <li>多チャンネル（5.1ch・7.1ch）を 2ch に混ぜる。端末のミキサーにまかせると、混ぜたあと全体を半分（−6dB）に
 *       下げるので、ここで下げずに混ぜる
 *   <li>増幅（利用者が再生中のメニューで選ぶ。既定はなし）
 *   <li>リミッター。混ぜた結果や増幅した結果が上限を超えるときだけ、超えないところまで音量を下げる。
 *       音を割らない（上限で切り落とさない）ための処理で、上限を超えないあいだは何も変えない
 * </ol>
 *
 * リミッターの動き: 1 フレーム（全チャンネルの 1 サンプル分）ごとに、いちばん大きいチャンネルの絶対値を見る。
 * いまの下げ幅のままでは上限を超えるなら、その場で、ちょうど上限に収まる下げ幅にする（先読みはしない。遅れが出ない）。
 * 超えなくなったら、下げ幅をゆっくり（約 0.3 秒の時定数で）元へ戻す。大きい音が続く間は下げたままなので、
 * 波形の山だけが削れて歪む、ということが起きにくい。
 *
 * 入力のチャンネルの並びは Android の並び: 6ch = FL FR FC LFE BL BR、8ch = FL FR FC LFE BL BR SL SR。
 */
public final class LoudnessDsp {

  /** 上限（16 ビットの最大より少し下。約 −0.3dB）。 */
  private static final float CEILING = 31600f;

  /** センターとサラウンドを左右へ入れるときの係数（−3dB。ITU-R BS.775 の 2ch への混ぜ方）。 */
  private static final float MINUS_3_DB = 0.70710678f;

  /** LFE を左右へ入れるときの係数（−6dB）。低音を落とさず、上限を超えにくくする。 */
  private static final float LFE_GAIN = 0.5f;

  /** 下げ幅を元へ戻す時定数（秒）。 */
  private static final float RELEASE_SECONDS = 0.3f;

  private final int inputChannels;
  private final int outputChannels;
  private final float releaseStep;

  /** 増幅（倍率）。再生中に別のスレッドから変えられる。 */
  private volatile float boost = 1f;

  /** リミッターのいまの下げ幅（1 = 下げていない）。 */
  private float limiterGain = 1f;

  /** いちばん深く下げたときの下げ幅（診断用）。 */
  private float deepestGain = 1f;

  private final float[] frame;

  /**
   * @param inputChannels 入力のチャンネル数
   * @param downmix 6ch か 8ch を 2ch に混ぜるか（ほかのチャンネル数では無視する）
   * @param sampleRate サンプリング周波数（リミッターの戻りの速さに使う）
   */
  public LoudnessDsp(int inputChannels, boolean downmix, int sampleRate) {
    this.inputChannels = inputChannels;
    boolean mix = downmix && (inputChannels == 6 || inputChannels == 8);
    this.outputChannels = mix ? 2 : inputChannels;
    this.frame = new float[outputChannels];
    // 1 サンプルごとに、残りの下げ幅のこの割合だけ戻す
    this.releaseStep = 1f - (float) Math.exp(-1.0 / (RELEASE_SECONDS * sampleRate));
  }

  public int outputChannels() {
    return outputChannels;
  }

  /** 増幅をデシベルで決める（0 = なし）。 */
  public void setBoostDb(float db) {
    boost = (float) Math.pow(10.0, db / 20.0);
  }

  /** 何も変えないか（増幅なし・混ぜなし）。そのときは、呼ぶ側が入力をそのまま通してよい。 */
  public boolean isIdentity() {
    return outputChannels == inputChannels && boost == 1f && limiterGain == 1f;
  }

  /** リミッターの状態を戻す（シークや、別のファイルへ移ったとき）。 */
  public void reset() {
    limiterGain = 1f;
    deepestGain = 1f;
  }

  /** いちばん深く下げたときの下げ幅（dB。0 = 一度も下げていない）。 */
  public float deepestReductionDb() {
    return (float) (20.0 * Math.log10(deepestGain));
  }

  /**
   * @param in 入力（フレーム × 入力のチャンネル数）
   * @param frames フレームの数
   * @param out 出力（フレーム × 出力のチャンネル数）。in と同じ配列でもよい（出力のチャンネル数が入力以下なので、前から書いて壊れない）
   */
  public void process(short[] in, int frames, short[] out) {
    final float gain = boost;
    final int ic = inputChannels;
    final int oc = outputChannels;
    final boolean mix = oc != ic;
    float lim = limiterGain;
    float deepest = deepestGain;
    for (int f = 0; f < frames; f++) {
      final int base = f * ic;
      if (mix) {
        final float center = in[base + 2] * MINUS_3_DB;
        final float lfe = in[base + 3] * LFE_GAIN;
        float left = in[base] + center + lfe + in[base + 4] * MINUS_3_DB;
        float right = in[base + 1] + center + lfe + in[base + 5] * MINUS_3_DB;
        if (ic == 8) {
          left += in[base + 6] * MINUS_3_DB;
          right += in[base + 7] * MINUS_3_DB;
        }
        frame[0] = left * gain;
        frame[1] = right * gain;
      } else {
        for (int c = 0; c < oc; c++) {
          frame[c] = in[base + c] * gain;
        }
      }
      float peak = 0f;
      for (int c = 0; c < oc; c++) {
        final float a = Math.abs(frame[c]);
        if (a > peak) {
          peak = a;
        }
      }
      if (peak * lim > CEILING) {
        // このフレームが上限に収まる下げ幅へ、その場で下げる
        lim = CEILING / peak;
        if (lim < deepest) {
          deepest = lim;
        }
      } else if (lim < 1f) {
        // ゆっくり戻す。戻した結果でこのフレームが上限を超えるなら、超えないところで止める
        float next = lim + (1f - lim) * releaseStep;
        if (peak * next > CEILING) {
          next = CEILING / peak;
        }
        lim = next > 0.9999f ? 1f : next;
      }
      final int obase = f * oc;
      for (int c = 0; c < oc; c++) {
        final float v = frame[c] * lim;
        // 上の計算で上限に収まっている。丸めの誤差のために、念のため範囲に収める
        out[obase + c] = (short) Math.max(-32768f, Math.min(32767f, Math.round(v)));
      }
    }
    limiterGain = lim;
    deepestGain = deepest;
  }
}
