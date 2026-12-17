# Atalhos para WSL/Git Bash. No PowerShell use diretamente .\scripts\*.ps1
PS = powershell -NoProfile -ExecutionPolicy Bypass -File

setup:        ; $(PS) scripts/setup.ps1
start:        ; $(PS) scripts/start.ps1
build:        ; $(PS) scripts/start.ps1 -Build
stop:         ; $(PS) scripts/stop.ps1
reset:        ; $(PS) scripts/reset.ps1
health:       ; $(PS) scripts/healthcheck.ps1
test:         ; $(PS) scripts/run-tests.ps1
pipeline:     ; $(PS) scripts/pipeline.ps1
demo-race:    ; $(PS) scripts/demo-race-condition.ps1
demo-timeout: ; $(PS) scripts/demo-timeout.ps1
demo-saga:    ; $(PS) scripts/demo-saga.ps1
demo-recon:   ; $(PS) scripts/demo-reconciliation.ps1

.PHONY: setup start build stop reset health test pipeline demo-race demo-timeout demo-saga demo-recon
