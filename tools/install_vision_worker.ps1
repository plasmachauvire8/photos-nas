# Installe le worker d'analyse IA comme tâche planifiée (ouverture de session, sans fenêtre, relancé s'il s'arrête).
# À lancer une fois, dans PowerShell, par l'utilisateur du PC :
#     powershell -ExecutionPolicy Bypass -File tools\install_vision_worker.ps1
# Prérequis : Ollama avec qwen2.5vl:7b, Pillow (pip install pillow),
#             tools\vision_worker.env (VISION_API_URL=... et VISION_WORKER_KEY=...).
# Désinstaller : Unregister-ScheduledTask -TaskName "Photos NAS - worker IA" -Confirm:$false
$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$script = Join-Path $here "vision_worker.py"
if (-not (Test-Path (Join-Path $here "vision_worker.env"))) {
    throw "tools\vision_worker.env manquant (VISION_API_URL=<URL du serveur>, VISION_WORKER_KEY=<clé du worker>)"
}
$pythonw = (Get-Command pythonw).Source

$action = New-ScheduledTaskAction -Execute $pythonw -Argument "`"$script`"" -WorkingDirectory $here
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
# relance toutes les 5 min en cas d'arrêt, pas de limite de durée, ne démarre pas sur batterie
$settings = New-ScheduledTaskSettingsSet -RestartInterval (New-TimeSpan -Minutes 5) -RestartCount 999 `
    -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew
Register-ScheduledTask -TaskName "Photos NAS - worker IA" -Action $action -Trigger $trigger -Settings $settings `
    -Description "Décrit les photos en file sur le serveur Photos NAS avec Ollama ($script)" -Force | Out-Null
Start-ScheduledTask -TaskName "Photos NAS - worker IA"
"Tâche installée et démarrée. Journal : $here\vision_worker.log"
