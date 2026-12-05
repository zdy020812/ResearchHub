# 社区 Markdown 图片编辑与演示账号

## 图片操作

在「经验社区 → 写笔记 / 编辑笔记」中，把光标放到需要插图的位置，再点击「插入图片」。选择 PNG/JPEG 后进入本地编辑弹窗，此时没有上传请求。

- 顺时针、逆时针每次旋转90°，保留当前选区所对应的内容。
- 拖动裁剪框的八个边角调整自由比例选区，拖动图片调整位置。
- 滚轮、缩放条和加减按钮缩放；方向键移动图片，Shift 加快移动。
- 「重置」恢复自动方向校正后的完整图片，而不是恢复 JPEG 未校正的物理方向。
- 「取消」不上传、不改变正文，返回原光标；「确认并上传」成功后把 `![图片](URL)` 插入原光标/选中范围，光标移到图片语法后。
- 上传失败保留选区和正文，可以直接重试。上传期间防止重复提交或关闭弹窗。

前端校验原文件及实际内容，仍限制单张10MiB、PNG/JPEG。JPEG 在私有字节副本中读取并中和 EXIF Orientation，再对解码像素显式处理1–8种旋转/镜像，避免浏览器自动校正后再次旋转。Canvas 重新编码后的文件不携带原始相机 EXIF。编辑工作画布最长边4096，最终输出最长边2048，与既有服务端图片规格一致；PNG保留透明通道，JPEG按JPEG编码，必要时继续缩小以满足10MiB限制。

继续使用 `POST /api/community/images`，没有新增上传接口或改变权限：服务端仍解码校验、重编码PNG、绑定上传者与单篇笔记。私密图片仅作者可读；撤回、下架、删除和作者停用后按当前权限阻断。未关联图片仍由既有24小时清理规则处理。Markdown只渲染既有安全图片URL，`max-width:100%; height:auto` 保持比例并约束容器宽度。

## 在正文里设置图片显示宽度

保留上传后得到的图片地址，把 `![图片](地址)` 改为以下写法；`图片地址`需要替换为原来的 `/api/community/images/…` 完整地址。

```html
<img src="图片地址" alt="图片说明" width="50%" />

<img src="图片地址" alt="图片说明" width="300" />
```

`50%`以所在正文容器宽度为基准，`300`或`300px`表示像素宽度。高度自动按原始比例计算，手机屏幕较窄时仍不超过容器。支持大于0且不超过100%的百分比（最多两位小数），以及1–4096的整数像素；无效宽度按默认比例展示。图片标签前后留空行，避免与其他HTML块混在一起。

这是针对`img`的受控扩展，共用编辑预览、成员详情与管理员预览。只读取`src`、`alt`、`width`，不把原始HTML交给浏览器执行；`height`、`style`、`srcset`和事件属性不会传入图片组件。脚本、iframe等仍过滤，外部图片仍只显示占位；代码块内的`<img>`仍作为代码展示。使用别人的附件、私密图片或已撤回图片，继续受原接口权限约束。

Chrome专项覆盖百分比/像素、大小写和引号形式、内联/多图/列表/引用/表格、手机比例及最大宽度、无效值回退、脚本/样式/事件/srcset/外部请求过滤、代码与原Markdown，以及保存私密→公开→成员与管理员预览→刷新→撤回。结果见 [HTML图片宽度验收](COMMUNITY_HTML_IMAGE_RESULTS.json)。

## 三个持久测试账号

以下账号按用户明确要求保留在本机数据库中，不属于自动清理的隔离验收账号。

| 邮箱 | 密码 | 昵称 | 内容方向 |
| --- | --- | --- | --- |
| test1@qq.com | test1 | 林序（测试） | 实验复现、GPU、训练与交接 |
| test2@qq.com | test2 | 周予（测试） | 接口、Redis、前端体验与排障 |
| test3@qq.com | test3 | 沈禾（测试） | 论文阅读、RAG、引用与评测 |

第三个账号昵称为「沈禾（测试）」。三个都是普通成员。每人12篇公开笔记，合计36篇、108条针对正文的评论、6张原创示意图、3个字母头像和6条互相关注关系，另有不同分布的点赞与收藏。笔记包含代码、表格、列表、检查表、阅读卡、周记、故障分析和设计讨论，发布时使用实际服务器时间，不伪造历史日期。昵称、标签及文末明确标注测试/演示，示例不冒充真实实验测量。

创建账号直接写入BCrypt测试密码并记录初始化审计；未向QQ发信，未调用模型，未放宽正常设置密码的最少6字符规则。公开笔记、图片、评论与关系全部走现有用户接口，保留鉴权、CSRF、权限和投影更新。

```bash
# 只显示计划
ai-service/.venv/bin/python scripts/seed-community-demo.py
# 明确写入当前本机环境；重复执行不重复发帖/评论或上传已关联图片
ai-service/.venv/bin/python scripts/seed-community-demo.py --apply
```

脚本限本机后端和正常 `researchhub:` 命名空间，使用固定请求键识别演示内容。不会覆盖同名非演示账号，不重发被删除/下架/撤回的笔记，不修改已有正文或恢复已删除评论。普通社区统计会包含这些已明确标识的演示成员及互动，不能将该数据作为真实社区活跃成果。

## 验证

```bash
./scripts/frontend.sh run build
M6_BROWSER_SCRIPT=browser-community-images.cjs M6_REPORT_FILE=COMMUNITY_IMAGE_RESULTS.json \
  ai-service/.venv/bin/python tests/m6_acceptance.py
ai-service/.venv/bin/python tests/m6_acceptance.py
M6_BROWSER_SCRIPT=browser-community-html-images.cjs M6_REPORT_FILE=COMMUNITY_HTML_IMAGE_RESULTS.json \
  ai-service/.venv/bin/python tests/m6_acceptance.py
# 已初始化本机测试内容后的只读浏览器检查
node tests/browser-community-demo.cjs
```

图片专项验证8种EXIF方向的最终上传像素，裁剪、缩放、移动、双向旋转、重置、取消无请求、上传失败重试、光标与选择替换、2048最长边、桌面/390px比例预览，以及大于5MiB、恰好10MiB和超限/伪装文件。社区回归验证发布、图片权限、互动、关注、撤回、管理下架/恢复、重启、统计与手机布局。三个实际测试账号分别通过浏览器密码登录，验证每人12篇、每篇3条评论、关注动态和已关联图片。

原始结果：[图片编辑](COMMUNITY_IMAGE_RESULTS.json)、[初始化及重复执行](COMMUNITY_DEMO_RESULTS.json)、[三账号浏览器](COMMUNITY_DEMO_BROWSER_RESULTS.json)、[社区回归](M6_RESULTS.json)。页面：[图片编辑桌面](images/community-image-editor-desktop.png)、[图片编辑手机](images/community-image-editor-mobile.png)、[手机正文预览](images/community-image-preview-mobile.png)、[演示社区](images/community-demo-desktop.png)。
