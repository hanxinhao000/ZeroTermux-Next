[English](0006-chinese-line-breaking.en.md)

# 0006 中文按词换行，信息项整项换行

状态：已采纳

## 背景

Android 对中文逐字断行，常把“发行版”“电池优化”这样的词拆在两行，“·”连接的多项信息也会从中间断开。

## 决定

所有界面文字经过 `common/TextWrapping.kt` 的 `stringResource` 和 `pluralStringResource`：用 ICU 分词，在词内插入不可断开的连接符，并用词表补充通用词典分不对的产品用语。多项信息用 `facts()` 连接，每项内部不断开；嵌入句子的名称用 `keepTogether()`。

## 理由

写不下时整项换到下一行，读起来不被打断；分词结果有缓存，滚动时没有额外开销。

## 考虑过的其他方案

逐处手工调整文案长度；依赖系统断行。
