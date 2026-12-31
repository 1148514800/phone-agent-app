# 0.8.5 单图交接与票据识别

|入口|用户操作|可读取的范围|
|---|---|---|
|AI Camera 0.8.2 (11)|拍照，打开刚拍照片的详情，选择“交给手机助手核对票据”|这次拍摄已保存的照片|
|AI Gallery 0.5.2 (7)|在照片详情中点同一入口|当前可预览的一张图|
|Phone Agent 0.8.5 (39)|点对话页顶部票据按钮，使用系统选图器|本次选中的单张图|

原有 camera.prepare_vision 和 gallery 视觉任务在来源应用中分析，AAP 只向助手返回文本及有限结构化结果。无法从这些结果复核原图、金额角色或像素变化。因此本版增加单张照片的前台交接，两端原有视觉任务、相册索引、权限、相机拍摄策略和 AAP v0.1 保持不变。没有直接访问来源应用私有数据的接口。

## 交接和失效

[ReceiptImageContract](../android/transport-binder/src/main/kotlin/com/paos/transport/binder/ReceiptImageContract.kt) 沿用签名核验机制。发送方先核验已安装的助手并解析专用 action，固定目标组件，使用 startActivityForResult 交接。ClipData 中只有一个 content URI 和临时只读授权。接收端以系统提供的 callingPackage 及现有签名、UID 身份校验识别 Camera 或 Gallery。额外内容、转发 Intent、多图、写或持久授权均拒绝。只在新 Activity 的首次创建时处理，忽略重建及 onNewIntent。助手自己的 PickVisualMedia 路径不信任外部启动参数。

[ReceiptSource](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/receipt/ReceiptSource.kt) 给每个选择分配新引用，读取前后检查单图权限与发送方身份。按原始字节计算 SHA-256，原图最大 16 MiB，最长边不超过 32768，最多一亿像素。采样预览最长边 1920 像素，按 EXIF 旋转和翻转，在白底上重新绘制后输出 JPEG，质量 85，上限 2 MiB。不携带原始 EXIF，不申请长期 URI 授权，不把图片写入助手文件、记忆、对话或 AAP。发送前、收到模型响应后、确认草稿后、审批前后均重新读取并比较摘要。修改、撤销或读取失败使该次结果失效。读取与远程业务事务不能组成分布式原子操作，最后一次复核之后发生的源文件更改无法撤回已提交消费。

## 独立的一次性外传决定

- 助手先展示本地预览、模型名、服务商和 HTTPS 主机，用户选择“仅允许这一次”后才可上传。授权的是压缩图全部可见内容和固定识别提示。即使不提取姓名、卡号、二维码等字段，图片上的这些内容仍会被模型服务看到。含敏感内容时先取消并自行遮挡，再选图。
- [ReceiptVision](../android/phone-agent/src/main/kotlin/com/paos/phoneagent/receipt/ReceiptVision.kt) 使用已有 ModelConfigStore 和前台模型路由。绑定提供方指纹、凭证代际、策略版本和权限账本代际。仅一次取出当前选择，发送前和回包时复核。后台、取消、授权变化或凭证切换不允许复用批准。已经离开手机的请求不能撤回。
- [OpenAI Compatible](../android/model-openai-compatible/src/main/kotlin/com/paos/model/openai/OpenAiCompatibleModelProvider.kt) 仅在单次前台模型请求内编码 JPEG，使用一条 user 消息和 image_url。无历史、工具、流式发送、图片重试或重定向。请求体发送前的两次检查独立于读取许可。图片字段不进入可序列化消息。模型必须支持该格式。未配置视觉模型、输出被截断或含工具调用时停止。
- [ReceiptParser](../android/agent-core/src/main/kotlin/com/paos/agent/core/receipt/ReceiptParser.kt) 使用受限 JSON 和本机来源引用。实付、应付总额、单价、税费、折扣、余额和找零分开处理。图中命令没有工具执行权。商户和商品名有长度、控制字符和部分敏感模式过滤，无法保证模型一定识别正确或完全脱敏。提交前逐笔核对。
- 审核页面、上传许可和最终审批启用安全窗口。草稿只在当前界面内存中存活。退到后台、页面销毁或超时要重新选择。普通版完成核对后不保存，隔离试点必须选择申请记账并在查重之后另行审批。结果未知按[恢复流程](PAOS_0_8_5_APPROVAL.md)处理。

[样本与评测](PAOS_0_8_5_SAMPLES.md) · [验收边界](PAOS_0_8_5_REPORT.md)
