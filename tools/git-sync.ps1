#Requires -Version 5.1
<#
.SYNOPSIS
  美言输入法仓库专用的 Git 同步脚本（给人和 AI 共用）。

.DESCRIPTION
  针对本项目的实际环境做了特殊处理，直接手敲 git 命令会出问题：

  1. 网络经 Steam++ 劫持（github.com -> 127.0.0.1），大文件传输极不稳定，
     原生 `git fetch` 会去下载 40MB 的 dist/mila.apk，实测下到 14MB 就连接重置。
     本脚本的 fetch 一律带 --filter=blob:limit=1m，只拉 1MB 以下的文件。

  2. 仓库是「部分克隆 + 稀疏检出」，dist/ 被排除在检出之外，
     dist/mila.apk 在索引里但不在磁盘上——这是故意的，不要去 checkout 它。

  3. push 经常被线路重置，脚本自动重试 5 次，每次间隔 6 秒。

.PARAMETER Action
  pull   拉取远端更新（快进合并）
  push   提交并推送本地改动
  status 查看当前状态

.PARAMETER Message
  push 时的提交信息。不填则自动生成。

.PARAMETER Path
  push 时要额外纳入的新文件/目录（可多个）。
  不默认 -A 是为了避免把根目录的临时图片等垃圾一起提交。

.PARAMETER Stash
  pull 时工作区有未提交改动，自动 stash -> 拉取 -> pop。

.EXAMPLE
  .\tools\git-sync.ps1 status

.EXAMPLE
  .\tools\git-sync.ps1 pull

.EXAMPLE
  .\tools\git-sync.ps1 push -Message "feat: 新增按键震动开关"

.EXAMPLE
  .\tools\git-sync.ps1 push -Message "feat: 新增 Foo.java" -Path app/src/main/java/com/meiyan/ime/Foo.java
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('pull', 'push', 'status')]
    [string]$Action,

    [string]$Message,

    [string[]]$Path,

    [switch]$Stash
)

$ErrorActionPreference = 'Stop'

$RepoRoot = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path (Join-Path $RepoRoot '.git'))) {
    Write-Host "[错误] 找不到仓库：$RepoRoot" -ForegroundColor Red
    exit 1
}
Set-Location $RepoRoot

function Invoke-Git {
    param([string[]]$GitArgs)
    # git 会把正常提示写到 stderr（如 LF/CRLF 警告），默认会被 EAP=Stop 提升为异常，
    # 这里临时降级，退出码另行判断。
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $tmp = [System.IO.Path]::GetTempFileName()
    try {
        & git @GitArgs *> $tmp
        $code = $LASTEXITCODE
        $out = @(Get-Content -Path $tmp -Encoding UTF8 -ErrorAction SilentlyContinue)
        return @{ Output = $out; Code = $code }
    }
    finally {
        $ErrorActionPreference = $prevEap
        Remove-Item $tmp -Force -ErrorAction SilentlyContinue
    }
}

function Get-Count {
    param([string[]]$GitArgs)
    $r = Invoke-Git $GitArgs
    $v = ($r.Output | Select-Object -First 1)
    return [int]$v
}

function Show-Status {
    Write-Host "=== 位置 ===" -ForegroundColor Cyan
    Write-Host "  仓库：$RepoRoot"
    $branch = (Invoke-Git @('rev-parse', '--abbrev-ref', 'HEAD')).Output
    Write-Host "  分支：$branch"

    Write-Host "=== 与远端的关系 ===" -ForegroundColor Cyan
    $sb = (Invoke-Git @('status', '-sb')).Output | Select-Object -First 1
    Write-Host "  $sb"

    $ahead = Get-Count @('rev-list', '--count', 'origin/main..HEAD')
    $behind = Get-Count @('rev-list', '--count', 'HEAD..origin/main')
    if ($behind -gt 0) { Write-Host "  落后远端 $behind 个提交 —— 建议执行 pull" -ForegroundColor Yellow }
    if ($ahead -gt 0) { Write-Host "  本地领先 $ahead 个提交 —— 建议执行 push" -ForegroundColor Yellow }

    Write-Host "=== 未提交的改动 ===" -ForegroundColor Cyan
    $changed = (Invoke-Git @('status', '--porcelain', '--untracked-files=no')).Output
    if ($changed) { $changed | ForEach-Object { Write-Host "  $_" } } else { Write-Host "  （无）" }

    Write-Host "=== 未跟踪的文件（不会自动提交）===" -ForegroundColor Cyan
    $untracked = (Invoke-Git @('ls-files', '--others', '--exclude-standard')).Output
    if ($untracked) { $untracked | ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray } } else { Write-Host "  （无）" }
}

function Invoke-Pull {
    Write-Host "[1/3] 检查工作区..." -ForegroundColor Cyan
    $dirty = (Invoke-Git @('status', '--porcelain', '--untracked-files=no')).Output
    $stashed = $false
    if ($dirty) {
        if (-not $Stash) {
            Write-Host "  工作区有未提交的改动，已中止。" -ForegroundColor Yellow
            Write-Host "  先 commit 或加 -Stash 自动暂存：.\tools\git-sync.ps1 pull -Stash" -ForegroundColor Yellow
            $dirty | ForEach-Object { Write-Host "    $_" }
            exit 2
        }
        Write-Host "  自动 stash 未提交改动..." -ForegroundColor Yellow
        Invoke-Git @('stash', 'push', '-m', 'git-sync auto stash') | Out-Null
        $stashed = $true
    }

    Write-Host "[2/3] 从远端拉取（过滤大文件）..." -ForegroundColor Cyan
    $r = Invoke-Git @('fetch', '--filter=blob:limit=1m', 'origin', '--no-tags', '--prune')
    if ($r.Code -ne 0) {
        Write-Host "  失败：" -ForegroundColor Red
        $r.Output | ForEach-Object { Write-Host "    $_" -ForegroundColor Red }
        exit 1
    }

    $behind = Get-Count @('rev-list', '--count', 'HEAD..origin/main')
    if ($behind -eq 0) {
        Write-Host "  已是最新，无需更新。" -ForegroundColor Green
    }
    else {
        Write-Host "  远端有 $behind 个新提交，正在快进合并..." -ForegroundColor Cyan
        $new = (Invoke-Git @('log', '--oneline', 'HEAD..origin/main')).Output
        $new | ForEach-Object { Write-Host "    $_" }
        $m = Invoke-Git @('merge', '--ff-only', 'origin/main')
        if ($m.Code -ne 0) {
            Write-Host "  无法快进（本地有分叉提交）：" -ForegroundColor Red
            $m.Output | ForEach-Object { Write-Host "    $_" -ForegroundColor Red }
            Write-Host "  请手动处理：git rebase origin/main" -ForegroundColor Yellow
            exit 3
        }
    }

    if ($stashed) {
        Write-Host "[3/3] 恢复之前暂存的改动..." -ForegroundColor Cyan
        $p = Invoke-Git @('stash', 'pop')
        if ($p.Code -ne 0) {
            Write-Host "  恢复失败，改动仍在 stash 里（git stash list 可查）" -ForegroundColor Red
            $p.Output | ForEach-Object { Write-Host "    $_" -ForegroundColor Red }
            exit 4
        }
    }

    Write-Host "完成。" -ForegroundColor Green
    Show-Status
}

function Invoke-Push {
    Write-Host "[1/4] 暂存改动..." -ForegroundColor Cyan
    if ($Path) {
        foreach ($p in $Path) {
            $a = Invoke-Git @('add', '--', $p)
            if ($a.Code -ne 0) { Write-Host "  无法暂存 $p" -ForegroundColor Red; exit 1 }
            Write-Host "  + $p"
        }
    }
    Invoke-Git @('add', '-u') | Out-Null

    $staged = (Invoke-Git @('diff', '--cached', '--name-only')).Output
    if (-not $staged) {
        Write-Host "  没有需要提交的改动。" -ForegroundColor Yellow
        Write-Host "  若是新增文件，请用 -Path 指定：-Path 路径1,路径2" -ForegroundColor Yellow
        exit 0
    }
    Write-Host "  待提交 $($staged.Count) 个文件："
    $staged | ForEach-Object { Write-Host "    $_" -ForegroundColor DarkGray }

    if (-not $Message) {
        $Message = "chore: 同步本地改动 $(Get-Date -Format 'yyyy-MM-dd HH:mm')"
        Write-Host "  未提供 -Message，使用默认：$Message" -ForegroundColor Yellow
    }

    Write-Host "[2/4] 提交..." -ForegroundColor Cyan
    $c = Invoke-Git @('commit', '-m', $Message)
    if ($c.Code -ne 0) {
        $c.Output | ForEach-Object { Write-Host "    $_" -ForegroundColor Red }
        exit 1
    }
    $c.Output | Select-Object -First 1 | ForEach-Object { Write-Host "  $_" }

    Write-Host "[3/4] 推送到 GitHub（失败自动重试 5 次）..." -ForegroundColor Cyan
    $ok = $false
    for ($i = 1; $i -le 5; $i++) {
        Write-Host "  第 $i 次尝试..." -ForegroundColor DarkGray
        $p = Invoke-Git @('push', 'origin', 'HEAD:main')
        if ($p.Code -eq 0) { $ok = $true; break }
        $msg = ($p.Output | Out-String)
        if ($msg -match 'non-fast-forward|fetch first|rejected') {
            Write-Host "  远端有新提交，推送被拒。" -ForegroundColor Red
            Write-Host "  请先执行：.\tools\git-sync.ps1 pull  然后再 push" -ForegroundColor Yellow
            exit 3
        }
        $last = ($p.Output | Select-Object -Last 1)
        Write-Host "  $last" -ForegroundColor DarkYellow
        Start-Sleep -Seconds 6
    }
    if (-not $ok) {
        Write-Host "  推送失败（网络问题），本地提交已保存，稍后重试 push 即可。" -ForegroundColor Red
        exit 1
    }

    Write-Host "[4/4] 完成。" -ForegroundColor Green
    $lastCommit = (Invoke-Git @('log', '--oneline', '-1')).Output
    Write-Host "  $lastCommit"
    Show-Status
}

switch ($Action) {
    'status' { Show-Status }
    'pull' { Invoke-Pull }
    'push' { Invoke-Push }
}
