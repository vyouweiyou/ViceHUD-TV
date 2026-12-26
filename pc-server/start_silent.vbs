Set shell = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
dir = fso.GetParentFolderName(WScript.ScriptFullName)
' Silently restore ADB reverse tunnel if Redmi monitor is connected over USB
On Error Resume Next
shell.Run "adb reverse tcp:37890 tcp:37890", 0, False
On Error GoTo 0
' Start ViceHUD PC Offload Server silently (no console window, uses pythonw.exe from PATH)
shell.Run "pythonw.exe """ & dir & "\gamesub_pc_server.py""", 0, False
