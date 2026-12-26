# 语音识别（ASR）

## 可用模型

每种语言（日语、英语、中文、韩语，以及「不确定」）都有一个**内置**的离线识别模型，由首页选择的「视频里说的是」决定默认用哪一个：一个只听那一种语言的模型，另一种语言就不会从它那里冒出来。**设置 › 字幕 › 语音识别模型**里还列出实测过的其他模型，可以自行下载并改用；首页的「识别模型」一行显示当前选的模型和它的下载状态。

| 选择 | 模型 | 大小 | 来源 |
|---|---|---|---|
| 日语 | **SenseVoice Small**（内置；sherpa-onnx int8 导出，指定日语，关闭 ITN） | 约 240 MB | [csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17](https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17) |
| 不确定 | Qwen3-ASR 0.6B（按需下载） | 约 941 MB | [Qwen/Qwen3-ASR-0.6B](https://huggingface.co/Qwen/Qwen3-ASR-0.6B)，sherpa-onnx int8 导出：[csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25](https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25) |
| 日语 | ReazonSpeech 纯日语（按需下载） | 约 160 MB | [csukuangfj/reazonspeech-k2-v2](https://huggingface.co/csukuangfj/reazonspeech-k2-v2) |
| 英语 | **Whisper base.en**（内置；sherpa-onnx int8 导出） | 约 160 MB | [csukuangfj/sherpa-onnx-whisper-base.en](https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base.en) |
| 英语 | Whisper small（按需下载） | 约 375 MB | [csukuangfj/sherpa-onnx-whisper-small](https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small) |
| 英语 | Whisper tiny.en（按需下载） | 约 103 MB | [csukuangfj/sherpa-onnx-whisper-tiny.en](https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny.en) |
| 中文 | **Paraformer 中文**（内置；FunASR Paraformer 小模型 int8 导出，中英混说也能听） | 约 82 MB | [csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09](https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09) |
| 韩语 | **Zipformer 韩语**（内置；KsponSpeech 训练的 int8 导出） | 约 76 MB | [k2-fsa/sherpa-onnx-zipformer-korean-2024-06-24](https://huggingface.co/k2-fsa/sherpa-onnx-zipformer-korean-2024-06-24) |
| 不确定 | **ReazonSpeech k2 v2 ja-en**（内置；一个模型兼听两种） | 约 77 MB | [csukuangfj/reazonspeech-k2-v2-ja-en](https://huggingface.co/csukuangfj/reazonspeech-k2-v2-ja-en) |

原始模型分别由 [ReazonSpeech](https://github.com/reazon-research/ReazonSpeech)、[FunAudioLLM SenseVoice](https://github.com/FunAudioLLM/SenseVoice) 与 [OpenAI Whisper](https://github.com/openai/whisper) 发布，Apache-2.0 / MIT 等开源许可。

**模型切换**（手机端）：不选时就是内置的那个；选按需下载的模型后，App 才开始下载，进度显示在同一行和首页，下完校验文件字节数与 SHA-256，和官方发布的一致才启用，否则该行显示失败原因并可以重试。下载的模型存在应用私有目录 `files/asr/<id>/`（内置的在 APK 的 `assets/models/asr/` 下）。开始字幕时加载选中的模型，换了模型从下一次开始字幕起生效；选中的模型没下载好时首页会拦下开始，并说明原因。模型目录在 `core/.../AsrModels.kt`（每个文件的地址、字节数、SHA-256 都固定），下载与校验在 `app/.../ModelStore.kt`。

### 关键实现细节

- **Qwen3-ASR（「不确定」的可选模型，按需下载 941 MB）**：一个多语语音编码器接 LLM 解码器，输出带标点和汉字的自然文本；输出没有可用的逐字时间戳，说话时的草稿也跑不动（每句要解码 1 秒以上），所以它**只用来说完的整句**（`AsrModels.Model.finalOnly`）：
  - 选中它时识别只做定稿，草稿不识别（等同「说完再出」，设置页和字幕工具栏会说明）；分段改为单句最长 5 秒、已说 3 秒后遇停顿即切，并给识别 6 个线程，让一句的解码停在 1.5 秒左右。
  - 加载后先解码一次 5 秒的静音：941 MB 的模型第一次解码要额外读盘，放在这里付掉，第一句字幕不受影响。
  - 实测（Snapdragon 8 Elite，6 线程）：5.1 秒音频解码 1.2 s（首句 2.1 s，含读盘）；同一段 Qwen 官方测试音频的输出与参考转写逐字一致。开发机的 Linux ARM 上 1.5 s 音频 0.68 s、5 s 音频 1.67 s。
  - 注意：这个模型**首次加载**在这台手机上花了约 7 分钟（装载时大量内存被换出到 swap，此时后台同时有其它任务在跑）；之后的会话应该快得多。体积也意味着下载和加载都比其它模型慢。
- **中文 Paraformer（内置 82 MB，按需不下载）**：FunASR Paraformer 的中文小模型，单句 5 秒音频在开发机 4 线程解码约 0.08–0.1 秒；没有逐字时间戳（和 Whisper 一样不做丢失修复），中英混说（如 `yesterday was 星期一`）会原样输出英文单词，输出不含标点。
  - 对比同场的 SenseVoice（语言设为 zh）在中文测试音频上输出一致，但体积 3 倍、解码约 2 倍慢；Paraformer 小模型更适合手机。
- **韩语 Zipformer（内置 76 MB，按需不下载）**：KsponSpeech 训练的 zipformer 转导模型，单句 3.5 秒音频在开发机 4 线程解码约 0.14 秒；trimmed 输出没有 ▁ 前缀（token 直接带空格），`Recognition.of` 字节对齐对不上时空时间戳（和 Whisper/Paraformer 一样不做丢失修复）。同场对比 SenseVoice(ko) 在测试音频上明显更差（漏字、多空格），所以选这个。
- **体积与打包方式**：五个内置语音模型连同 **Silero VAD**（0.6 MB）直接随应用打包分发（安装后的 APK 约 700 MB），按需下载的模型不在安装包里：
  - **Android**：存放在 APK 的 `assets/models/asr/{ja,en,zh,ko,ja-en}/` 下，构建时设置 `.onnx` 不压缩，由 `sherpa-onnx` 直接读取，无需首次启动解压。
  - **桌面端（macOS / Windows）**：存放在应用自带资源目录的 `models/asr/` 下。
- **首尾静音填充**：送入识别前，音频前后各补 **0.3 s 静音**——实测若有效语音从第 0 个采样点直接开始，ReazonSpeech 容易吞掉句首第一个词。
- **语种选择决定模型**：选日语默认用指定日语、关闭 ITN 的 SenseVoice，选英语默认用 Whisper base.en，选中文用 Paraformer 中文，选韩语用 Zipformer 韩语，选「不确定」用 ja-en 兼听两种；在设置里换用别的模型后，从下一次开始字幕起用新模型。
- **逐句过滤另一种文字**：即使选了语种专属的模型，也仍会做一次轻量过滤，去掉模型偶尔写出的一两个别的文字的字——英语会话（Whisper 偶尔写出汉字）去掉日文字符，日语会话去掉单独成词的英文（词的左右都是空格的那种）；只由它们组成的整句视为没有识别出内容，不显示、不翻译、不进上下文。字母直接贴着假名或汉字的词（如 `SCありがとう`、`ggです`），以及 `WWW`、`LOL`、`OK`、`GG`、`SC`、`BGM`、`AI`、`VR`、`SE`、`OP`、`ED` 这类常见缩写和笑声会保留。「不确定」不做过滤。影响只在这句话的原文识别上，翻译提示词、Jev 和译文不受影响。
- **时间戳**：SenseVoice 和 ReazonSpeech 都给出每个字/词的时间（SenseVoice 按字符输出，`Recognition.of` 按字符对齐），丢失修复（`Pipeline.kt` 中 `repairLoss`）靠它把较长识别里丢掉的词补回来；Whisper 在 sherpa-onnx 里不给可用的时间戳（全是 0），英文会话因此不做这一步。Whisper 的输入窗口固定 10 秒，每个分句都要按 10 秒编码，单句解码约 140–630 ms（ARM 开发机，4 线程），仍在实时以内。
- **已知局限**：真正的日语语音若被送进英文会话，Whisper 会把日语「听」成相似的英语甚至 `(speaking in foreign language)`；指定了语种的 SenseVoice 听到英语时通常直接写出英文（大小写被去掉），由日语会话的过滤去掉；选对语种仍是最重要的。SenseVoice 在年轻人口语上仍会出错（`test_ja_1` 22%），但明显好于 ReazonSpeech。

---

## 与 SenseVoice-Small 的实测对比

### 测试基准

- **硬件与环境**：Mac M4 Pro，2 线程，int8 量化，`sherpa-onnx` 1.13.8。
- **解码方式**：整句离线解码，音频首尾各补 0.3 s 静音。
- **数据集**：FLEURS 朗读语音测试集（日语 650 句、英语 647 句；注：朗读语料与真实直播口语存在差异）。
- **评测口径**：日语计算字错误率 **CER**（NFKC 归一化，去除标点与空格）；英语计算词错误率 **WER**（转小写，去除标点）。

### 对比结果

| 指标 | ReazonSpeech k2 v2 ja-en（现用） | SenseVoice-Small (2024-07-17) |
|---|---|---|
| **日语 CER** | **8.48%** | 7.52% |
| **英语 WER** | 22.66% | **8.33%** |
| **语种标签输出** | 无 | 有（ja 649/650，en 647/647） |
| **文本输出形态** | 日语无标点；英语全大写、无标点、数字拼写为单词 | 自带标点、大小写与阿拉伯数字 |
| **实时率（RTF，解码耗时 / 音频时长）** | **0.0075** | 0.0164（慢约 2.2 倍） |
| **单句解码中位数（日 / 英）** | **93 ms / 71 ms** | 203 ms / 157 ms |
| **模型文件体积** | **77 MB** | 239 MB |
| **加载后进程内存增量（macOS）** | **约 +214 MiB** | 约 +837 ~ 973 MiB |

### 评估说明与选型结论

1. **指标说明**：错误率基于上述自定义文本归一化脚本计算，不可与公开论文榜单直接横向对比；耗时仅统计 `decode_stream()` 在 Mac 上的表现。
2. **语言强制参数无效**：实测将 SenseVoice 的参数设为 `language="ja"` 时，夹杂的英语片段仍会被识别为英语，无法靠该参数规避跨语种误识。
3. **直播场景抽查**：在真实直播录音切片上对比，两款模型在短促口语片段上的输出分歧较大，因无标准参考文本，难以单凭朗读集断言谁在直播场景下绝对占优。

**当前选型结论**：继续采用 **ReazonSpeech**。它在日语上的准确率与 SenseVoice 差距很小，但**解码速度快一倍以上、安装包体积仅 1/3、内存占用不到 1/4**，更适合手机后台与桌面常驻同传；英语识别准确率较低属于当前权衡下的已知取舍。

---

## 分语种模型的实测对比（2026-12）

基准：ReazonSpeech 官方测试音频 `test_ja_1`、`test_ja_2`、`test_en_1`、`test_en_2`、`test_ja_en`，纯日语模型的 `test_wavs/1–5`，按应用真实的 `Segmenter` 切句（VAD 用逐帧能量近似）。日语用读音 CER（把汉字按假名读音比较，避免同音汉字的假错误），英语用词错误率。数字用于横向比较，不代表线上绝对准确率。

| 会话 | 模型 | 日语 CER | 英语 WER |
|---|---|---|---|
| 日语 | ja-en（第一版） | 10.5% | — |
| 日语 | 纯日语 ReazonSpeech（第二版） | 10.5% | — |
| 日语 | **SenseVoice（现用）** | **4.7%–5.0%** | — |
| 英语 | ja-en（第一版） | — | 22.1% |
| 英语 | **Whisper base.en（现用）** | — | **19.1%**（`test_en_1` 19% → 3.8%） |

- 新闻朗读（`test_wavs/1–5`）上 SenseVoice 的读音 CER 只有 1.6%，ReazonSpeech 约 10%；口语素材（`test_ja_1`）仍是它最弱的一档（22%）。
- Whisper 没有逐词时间戳，英文会话不参与丢失修复；它还会把背景噪声写成 `(cricket)`、把日语写成 `(speaking in foreign language)` 这类括号里的说明，这些现在由噪声行清理整行去掉（见上文「关键实现细节」），但个别不在规则里的英文注记仍可能漏出。
- 分句参数（首尾静音填充、前导静音、强制切分、结束静音）在 Whisper 上实测差异在 1.5 个百分点以内，维持原设定。
- 纯日语 ReazonSpeech 的贪婪解码换成 modified_beam_search（paths=4）合计 14.4% → 13.7%，现在三套模型统一用 modified_beam_search（SenseVoice 的解码由模型自身的 CTC 解码器决定）。

## 与纯日语模型的实测对比（2026-10，旧结论）

纯日语模型 [reazonspeech-k2-v2](https://huggingface.co/reazon-research/reazonspeech-k2-v2)（sherpa-onnx 导出版 `sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01`）曾被列为「消除日语被误识为英语」的候选，2026-10 实测后**不切换**：

| 指标 | ReazonSpeech k2 v2 ja-en（现用） | reazonspeech-k2-v2 纯日语 |
|---|---|---|
| **FLEURS 日语 CER**（口径同上，650 句） | 8.57% | 8.56% |
| **实时率（RTF，Mac M4 Pro，2 线程）** | **0.0080** | 0.0107（慢约 34%） |
| **模型文件体积**（int8 encoder + decoder + int8 joiner） | **77 MB** | 169 MB |
| **15 分钟真实直播：含英文字母的识别结果**（VAD 切出 141 段） | 1 段 | 0 段 |

- 现用模型在 FLEURS 上复测为 8.57%，与上文 8.48% 接近（相差 0.09 个百分点，可能来自 `sherpa-onnx` 版本或归一化细节），两次测量口径可以对比。
- 真实直播中「日语被识别成英语」只有 1 段（「スパチャすら」→「スーパーJUST」），问题本身很少出现；纯日语模型在朗读集上同样会输出英文字母（原文里的缩写）。
- 两个模型在直播片段上的 141 段里有 92 段输出不同，抽查 25 段互有优劣：纯日语模型有段落更准，也有整段只剩一个字、把「弾幕」识别成「段膜」的情况。
- `sherpa-onnx` 发布的 `sherpa-onnx-zipformer-ja-en-reazonspeech-2025-01-17` 与现用模型的文件逐字节相同，并非新版本。

结论：准确率相同，体积翻倍、速度更慢，而要解决的问题在直播中极少出现，继续使用现用模型。
