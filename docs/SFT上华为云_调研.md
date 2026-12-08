# 银盾 AntiFraud-SFT 上华为云调研

北京时间 2026 年 12 月 8 日。完成公开规格和计费调研。购买决策仍需目标地域报价、比赛代金券适用额度及 L40 实测。

## 规格与报价

| 方案 | 可核实规格 | 公开价格信息与待核项 |
| --- | --- | --- |
| ECS Pi2，`pi2.2xlarge.4` | 8 vCPU、32 GiB 内存，单卡 NVIDIA T4 16 GiB | 华为云新加坡历史配置示例 7.65 元/小时。现有 ECS 的相同地域、可用区实时报价待核 |
| ECS G6，`g6.xlarge.4` | 4 vCPU、16 GiB 内存，单卡 NVIDIA T4 16 GiB | 目标地域库存与按需单价待核 |
| ECS Pi3，`pi3.6xlarge.4` | 24 vCPU、96 GiB 内存，单卡 NVIDIA A30 24 GiB。华为云安卡拉区域文档已列出 | 比赛 ECS 所在地域能否购买及按需单价待核 |
| ModelArts 在线推理公共资源池 | 运行节点按规格、数量和时长收费，服务停止后计算停止计费，残留 OBS 按自身计费 | 华北—北京四官方另一个历史案例的 P4 8U32G 为 11 元/小时。需在目标地域在线推理配置页核实实际 GPU 规格及价格 |

[华为云中国站 GPU 规格](https://support.huaweicloud.com/productdesc-ecs/ecs_01_0045.html) · [华为云 Pi3 规格](https://support.huaweicloud.com/intl/zh-cn/tr-central-201-usermanual-ecs/zh-cn_topic_0097289624.html) · [Pi2 历史计费示例](https://support.huaweicloud.com/bhaaigcasd-aislt/bhaaigcasd_02.html) · [ModelArts 历史计费示例](https://support.huaweicloud.com/ecvm-aislt/ecvm_02.html) · [华为云价格计算器](https://www.huaweicloud.com/pricing/index.html) · [ModelArts 停止计费](https://support.huaweicloud.com/price-modelarts/price-modelarts-0026.html)

按比赛期间演练、评审合计开 20 小时估算。Pi2 以 7.65 元/小时的公开示例计算是 **153 元**，开 40 小时是 **306 元**。另计云盘和其他绑定资源。实际计算费为目标地域单价乘使用时长，代金券能覆盖的计算时长为适用剩余额度除以同一计费口径的单价。代金券范围、余额和有效期需从账户费用中心核实。本次没有核实到该账户余额和目标地域实时报价。 [代金券使用说明](https://support.huaweicloud.com/usermanual-billing/coupon_topic_00000004.html)

## 量化与稳定性验证

定版记录里学校 L40 上 GPU 整卡闲置占用是 **20,808 MiB**，仅可作历史参照。当前公网第三票健康检查失败，无法完成 L40 的量化显存、召回、误报实测。

实验入口是 `SFT_QUANTIZATION=int8`。它使用 Transformers 的 bitsandbytes 8-bit Linear，非量化部分用 FP16。T4 支持 LLM.int8()，16 GiB 能否支撑本权重、音频编码和多窗批量，需实测峰值。AWQ/GPTQ 需要与 Qwen2-Audio 相匹配的权重及音频校准验证，本轮先对一个 int8 候选实测。 [Transformers bitsandbytes 文档](https://huggingface.co/docs/transformers/v4.52.2/quantization/bitsandbytes)

1. 在 L40 的独立回环端口分别加载原始权重和 int8。固定权重版本、生成上限 768、分窗参数及并发。每个实例冷启动后记录 `/health` 的 `cudaPeakMiB`，并用 `nvidia-smi` 记录该进程峰值显存。
2. 在同一冻结 TAF-200 和 30 条真实通话上，各跑一次对照。两套数据的召回均不得下降，误报均不得上升。记录 P90、超时与 batch/serial 回退。用目标 GPU 实例单独复核显存和延迟。
3. 有成绩和目标地域报价后，再决定是否将 SFT 部署到同地域 VPC。ECS 通过内网调用云主服务，学校容器用作外部备用。主备超时须共享整条第三票的 60 秒预算，复用产品回归和健康检查。
