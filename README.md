# QS 磁贴扁平化

一个 LSPosed 模块，改 HyperOS 控制中心的磁贴视觉。

## 功能

- 磁贴开启时不再整块背景变白，只靠图标变色区分开关
- 图标颜色提亮提艳
- 卡片磁贴（WLAN、流量卡等）的深色文字翻白
- 「流量节省」磁贴图标缩回正常大小
- 融合设备中心小圈卡片用上官方柔光玻璃，支持 HyperLight 的柔光玻璃自定义
- 离线设备只灰图标，不灰玻璃

## 适用环境

**仅在系统界面 17.03.260226.r 上测试可用**，其他版本自测。

测试机：Redmi K80 Pro（24122RKC7C），HyperOS 4.0.4.0，Android 17。

需要 LSPosed（libxposed API 101 及以上）。模块已声明静态作用域，只勾「系统界面」即可。

## 安装

1. 安装 APK
2. LSPosed 里启用模块，作用域勾「系统界面」
3. 重启系统界面或重启手机

## 关于柔光玻璃

小圈卡片的玻璃用的是系统官方 Material 的默认 bionics 样式（`BionicsStyle(DEFAULT_GLASS_TOKEN)`），走 `View.setMiGlass()` 通道，和 QS 磁贴同一套。装了 HyperLight 并开启柔光玻璃时，它的自定义参数会一起作用到小圈卡片上；没装也能正常用。

## 构建

```
./gradlew assembleRelease
```

需要 Android SDK Platform 37.2 和 JDK 17+。开源版 release 用 debug 签名，自行发布请换成自己的签名。
