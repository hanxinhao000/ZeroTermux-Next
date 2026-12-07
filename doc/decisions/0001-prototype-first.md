[English](0001-prototype-first.en.md)

# 0001 先完成界面，运行核心之后接入

状态：已采纳

## 背景

ZeroTermux 的主要问题在界面和交互：功能分散、第一次使用的人找不到入口。运行核心（PRoot、Termux 原生环境、AVF）的选型和接口还在讨论。

## 决定

先用 Kotlin、Jetpack Compose、Material 3 把全部页面和交互做完整，环境、终端、SSH、同步由模拟后端代替。模拟后端通过接口（如 `EnvironmentBackend`）与界面隔开，正式实现接入同一接口。

## 理由

界面可以独立评审、反复修改，不被运行核心的进度卡住；接口在界面完整后再定，能按实际需要设计。

## 考虑过的其他方案

先接运行核心再补界面：会重复 ZeroTermux 界面跟着功能堆叠的问题。
