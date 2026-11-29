# 中文预约与报表助手的真实模型评测

2026-11-29 在本机 CPU 上评测。使用提交 `e888c07` 的生产提示词、工具定义和 Java 业务校验，业务时间固定在上海 2026-11-26 10:00。10 条人工标注的独立验证题包括 6 条预约和 4 条报表，其中 4 条需要追问。样本量适合定位具体错误。分数只描述这批样例。

应用按员工预约入口或管理员报表入口指定唯一工具。工具调用指标统计模型返回指定函数名且参数可反序列化的次数；它衡量遵守工具协议的能力。整题匹配要求全部参数正确且通过业务校验。字段分数覆盖 6 条预约题，正确留空也计为命中；设备按集合比较。追问指标要求问到全部应补字段，且没有多问。

## 实测结果

| 指标 | Qwen3-0.6B Q8_0 | Qwen3-4B-Instruct-2507 Q4_K_M |
| --- | ---: | ---: |
| 指定工具调用被接受 | 10/10 | 10/10 |
| 整题参数完全匹配且通过业务校验 | 0/10 | 4/10 |
| 应追问时正确追问 | 1/4 | 3/4 |
| 预约日期正确 | 0/6 | 4/6 |
| 开始时间正确 | 3/6 | 5/6 |
| 时长正确 | 4/6 | 5/6 |
| 人数正确 | 5/6 | 6/6 |
| 设备正确 | 4/6 | 6/6 |
| 出现硬性条件放宽 | 6/6 | 4/6 |
| 调用或业务校验错误 | 1/10 | 0/10 |

两次运行使用相同的题目、提示词和评分器。0.6B 在 V03 返回了已过期的时段，业务层以 `TIME_OUT_OF_RANGE` 拒绝，触发了评测程序的错误断言。4B 的十条结果全部通过业务校验，其中六条与人工标注有偏差。[0.6B 逐题记录](qwen3-0.6b-holdout.json) · [4B 逐题记录](qwen3-4b-holdout.json)

**4B 的三个失败样例**

- V01 要求“九点半到十一点”。模型正确提取 09:30，却将时长算成 60 分钟，少订半小时。
- V03 只说“下周二早上”。预期日期是 12 月 1 日，并应追问几点开始。模型给出 11 月 29 日 09:00，业务层收到完整字段后便没有追问。
- V06 明确说“最早能提前一个半小时”。模型把上限从 90 分钟放宽到 180 分钟，可能推荐用户无法接受的时段。

## 复现

1. 从下表下载所选 GGUF，核对 SHA-256，并将其保存为当前目录的 `model.gguf`。两次运行均使用 llama.cpp 镜像 `ghcr.io/ggml-org/llama.cpp@sha256:472fde764c6c0d48d76f6563aeef68fedb7bb3514b2e2b5b71997cae26412ccb`，4 个 CPU 线程、4096 上下文、1 个并行请求、随机种子 42。应用请求温度为 0。
2. 在项目根目录执行下列 PowerShell 命令。另开终端运行 Maven。示例选用 4B；运行 0.6B 时，两处模型名改为 `Qwen3-0.6B-Q8_0`，并在服务启动参数末尾加上 `--reasoning off`。

~~~powershell
docker run --rm -p 127.0.0.1:18462:8080 --mount "type=bind,source=$((Resolve-Path model.gguf).Path),target=/models/qwen.gguf,readonly" ghcr.io/ggml-org/llama.cpp@sha256:472fde764c6c0d48d76f6563aeef68fedb7bb3514b2e2b5b71997cae26412ccb -m /models/qwen.gguf --alias Qwen3-4B-Instruct-2507-Q4_K_M --host 0.0.0.0 --port 8080 -c 4096 -t 4 --parallel 1 --jinja --seed 42
~~~

~~~powershell
$env:ROOMBOOK_AI_LIVE_EVAL = "1"
$env:ROOMBOOK_AI_EVAL_SPLIT = "holdout"
$env:ROOMBOOK_AI_MODEL = "Qwen3-4B-Instruct-2507-Q4_K_M"
$env:ROOMBOOK_AI_ENDPOINT = "http://127.0.0.1:18462/v1/chat/completions"
$env:DASHSCOPE_API_KEY = "local-eval"
mvn -f platform/pom.xml "-Dtest=ChineseAssistantEvalTest#evaluateConfiguredModel" test
~~~

| 权重下载 | GGUF SHA-256 |
| --- | --- |
| [Qwen3-0.6B，Q8_0](https://huggingface.co/Qwen/Qwen3-0.6B-GGUF/blob/23749fefcc72300e3a2ad315e1317431b06b590a/Qwen3-0.6B-Q8_0.gguf) | `9465e63a22add5354d9bb4b99e90117043c7124007664907259bd16d043bb031` |
| [Qwen3-4B-Instruct-2507，Q4_K_M](https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF/blob/a06e946bb6b655725eafa393f4a9745d460374c9/Qwen3-4B-Instruct-2507-Q4_K_M.gguf) | `3605803b982cb64aead44f6c1b2ae36e3acdb41d8e46c8a94c6533bc4c67e597` |

程序先将逐题 JSON 写入 `platform/target/ai-eval/`，再检查业务校验或调用错误数。有此类错误时 Maven 返回失败，仍可读取完整结果。运行所用的[验证集](../../platform/src/test/resources/ai-eval/holdout.jsonl)摘要为 `c6e87305c374b6931e6fee3acf0812a7d0d9ac80c248991ca9871d3074efde4f`。
