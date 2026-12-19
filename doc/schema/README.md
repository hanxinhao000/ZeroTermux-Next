# JSON Schema 与区域契约 / JSON Schemas and region contracts

`plugin-manifest.schema.json` 与 `plugin-page.schema.json` 描述插件清单和页面文件，用法见 [doc/plugins.md](../plugins.md)。
`plugin-manifest.schema.json` and `plugin-page.schema.json` describe plugin manifests and page files; see [doc/plugins.en.md](../plugins.en.md) for how to use them.

`region-contract.schema.json` 与 `regions/` 是区域契约的机器可读描述：每个区域的每个主版本一个文件，写明参数与结果字段、类别、敏感度、可用行为、是否试验和不变式。目前只供内部使用，区域尚未向插件开放，文件格式可能调整。
`region-contract.schema.json` and `regions/` are the machine-readable description of region contracts: one file per region and major version, listing argument and result fields, category, sensitivity, offered behaviors, whether the region is experimental, and its invariants. They are for internal use only for now, since regions are not open to plugins yet, and the format may change.

`regions/` 由代码里的契约导出，不要手改。改了契约后，运行 `./gradlew :app:testDebugUnitTest --tests '*RegionContractDocumentsTest' -Dzt.exportRegions=true` 重新导出，再提交差异；一致性测试会在文件与代码不符时失败。
The files in `regions/` are exported from the contracts in code and must not be edited by hand. After changing a contract, run `./gradlew :app:testDebugUnitTest --tests '*RegionContractDocumentsTest' -Dzt.exportRegions=true` to export again and commit the diff; the consistency test fails when the files and the code disagree.
