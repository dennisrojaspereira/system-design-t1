<#
.SYNOPSIS  Executa os testes automatizados (JUnit 5 + Testcontainers: PostgreSQL e Kafka reais).
.PARAMETER Suite  all | unit | integration | concurrency | idempotency
.EXAMPLE   .\scripts\run-tests.ps1 -Suite concurrency
#>
param([ValidateSet('all', 'unit', 'integration', 'concurrency', 'idempotency')] [string] $Suite = 'all')
. "$PSScriptRoot\_common.ps1"
$tasks = switch ($Suite) {
    'unit'        { @(':backend:test', ':fake-psp:test') }
    'integration' { @(':backend:integrationTest') }
    'concurrency' { @(':backend:concurrencyTest') }
    'idempotency' { @(':backend:idempotencyTest') }
    default       { @(':backend:test', ':fake-psp:test', ':backend:concurrencyTest', ':backend:idempotencyTest', ':backend:integrationTest') }
}
Write-Step "Gradle $($tasks -join ' ')"
Push-Location $script:LabRoot
try {
    & .\gradlew.bat @tasks --continue
    $code = $LASTEXITCODE
} finally { Pop-Location }
Write-Host "Relatórios: backend\build\reports\tests\<suite>\index.html"
exit $code
