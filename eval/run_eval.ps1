param(
    [string]$BaseUrl = "http://localhost:8080",
    [switch]$IngestSamples
)

$ErrorActionPreference = "Stop"
$RootDir = Split-Path -Parent $PSScriptRoot

$health = Invoke-RestMethod -Uri "$BaseUrl/api/health" -Method Get
if (-not $health.llmConfigured) {
    Write-Error "后端尚未配置有效 LLM API Key，请先配置 backend/src/main/resources/application-local.yml"
    exit 1
}

if ($IngestSamples) {
    Write-Host ">>> 正在导入 4 份示例企业技术文档..." -ForegroundColor Cyan
    $samples = @(
        @{ Path = "sample-docs\redis-distributed-lock-spec.md"; Dept = "backend" },
        @{ Path = "sample-docs\microservice-incident-sop.md"; Dept = "all" },
        @{ Path = "sample-docs\release-rollback-handbook.md"; Dept = "sre" },
        @{ Path = "sample-docs\security-api-compliance.md"; Dept = "security" }
    )
    $existing = Invoke-RestMethod -Uri "$BaseUrl/api/kb/documents" -Method Get
    $existingNames = @($existing | ForEach-Object { $_.fileName })

    foreach ($s in $samples) {
        $fullPath = Join-Path $RootDir $s.Path
        $fileName = Split-Path -Leaf $fullPath
        if ($existingNames -contains $fileName) {
            Write-Host "  [跳过] $fileName 已存在"
            continue
        }
        $curlOut = curl.exe -s -X POST "$BaseUrl/api/kb/documents?department=$($s.Dept)" -F "file=@$fullPath"
        Write-Host "  [入库] $fileName -> $curlOut"
    }
}

$cases = Get-Content -Raw -Encoding UTF8 (Join-Path $PSScriptRoot "eval_dataset.json") | ConvertFrom-Json
$refusalPhrases = @("未检索到", "未收录", "无法回答", "没有相关", "无权访问", "抱歉", "无法提供", "未找到", "不清楚", "不存在", "知识库中未")

function Test-KeywordHit([string]$Text, [string[]]$Keywords) {
    if (-not $Keywords -or $Keywords.Count -eq 0) { return $true }
    $safeText = if ($null -eq $Text) { "" } else { $Text }
    $low = $safeText.ToLower()
    $hits = 0
    foreach ($kw in $Keywords) {
        if ($low.Contains($kw.ToLower())) { $hits++ }
    }
    return $hits -ge [Math]::Max(1, [Math]::Ceiling($Keywords.Count / 2.0))
}

function Test-Refusal($Result) {
    if ($Result.refused) { return $true }
    foreach ($p in $refusalPhrases) {
        if ($Result.answer -and $Result.answer.Contains($p)) { return $true }
    }
    return $false
}

$modes = @("direct", "vector_rag", "hybrid_rag", "hybrid_agent")
$summaryRows = @()

foreach ($mode in $modes) {
    $targetCases = if ($mode -eq "hybrid_agent") {
        $cases | Where-Object { $_.category -eq "multi_hop_tool" }
    } else {
        $cases | Where-Object { $_.category -ne "multi_hop_tool" }
    }

    $ragTotal = 0; $recallHits = 0; $ansHits = 0
    $refTotal = 0; $refHits = 0
    $toolTotal = 0; $toolHits = 0
    $ttftSum = 0; $latSum = 0; $n = 0

    Write-Host "`n>>> 正在评测模式 [$mode]（共 $($targetCases.Count) 条）..." -ForegroundColor Yellow
    foreach ($c in $targetCases) {
        $n++
        $body = @{ mode = $mode; query = $c.query; department = $c.department } | ConvertTo-Json -Compress
        $res = Invoke-RestMethod -Uri "$BaseUrl/api/eval/run" -Method Post -ContentType "application/json; charset=utf-8" -Body ([System.Text.Encoding]::UTF8.GetBytes($body))
        $ttftSum += [long]$res.ttftMs
        $latSum += [long]$res.totalLatencyMs

        if ($c.category -eq "rag_exact") {
            $ragTotal++
            $chunkText = ($res.citations | ForEach-Object { $_.content }) -join "`n"
            if (Test-KeywordHit $chunkText $c.expected_keywords) { $recallHits++ }
            if (Test-KeywordHit $res.answer $c.expected_keywords) { $ansHits++ }
        } elseif ($c.category.StartsWith("refusal_")) {
            $refTotal++
            if (Test-Refusal $res) { $refHits++ }
        } elseif ($c.category -eq "multi_hop_tool") {
            $toolTotal++
            $allToolsHit = $true
            foreach ($et in $c.expected_tools) {
                if (-not ($res.toolsUsed -contains $et)) { $allToolsHit = $false }
            }
            if ($allToolsHit -and (Test-KeywordHit $res.answer $c.expected_keywords)) { $toolHits++ }
        }
        Write-Host ("  [{0:D2}/{1:D2}] id={2} ({3}) ttft={4}ms total={5}ms refused={6}" -f $n, $targetCases.Count, $c.id, $c.category, $res.ttftMs, $res.totalLatencyMs, $res.refused)
    }

    $summaryRows += [PSCustomObject]@{
        Mode = $mode
        Recall = if ($mode -eq "direct" -or $mode -eq "hybrid_agent") { "-" } else { "{0:N1}%" -f ($recallHits * 100.0 / [Math]::Max(1, $ragTotal)) }
        Accuracy = if ($mode -eq "hybrid_agent") { "{0:N1}%" -f ($toolHits * 100.0 / [Math]::Max(1, $toolTotal)) } else { "{0:N1}%" -f ($ansHits * 100.0 / [Math]::Max(1, $ragTotal)) }
        Refusal = if ($mode -eq "hybrid_agent") { "-" } else { "{0:N1}%" -f ($refHits * 100.0 / [Math]::Max(1, $refTotal)) }
        AvgTtft = [Math]::Round($ttftSum / [Math]::Max(1, $n))
        AvgLat = [Math]::Round($latSum / [Math]::Max(1, $n))
    }
}

$reportLines = @(
    "# TechPilot 离线评测对比报告（30 条基准测试集）",
    "",
    "- 评测时间：$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')",
    "",
    "| 评测模式 | Recall@4 命中率 | 回答/多跳准确率 | 幻觉/越权拒答率 | 平均 TTFT (ms) | 平均总耗时 (ms) |",
    "| :--- | :---: | :---: | :---: | :---: | :---: |"
)
foreach ($r in $summaryRows) {
    $reportLines += "| ``$($r.Mode)`` | $($r.Recall) | $($r.Accuracy) | $($r.Refusal) | $($r.AvgTtft) | $($r.AvgLat) |"
}

$reportPath = Join-Path $PSScriptRoot "eval_report.md"
$reportLines -join "`n" | Set-Content -Encoding UTF8 $reportPath
Write-Host "`n✅ 评测报告已生成：$reportPath" -ForegroundColor Green
