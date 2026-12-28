; ============================================================
; 阅读器 Windows 安装包（Inno Setup 7）
;
; 前置：先打包 exe，再运行本脚本编译安装包
;   .venv\Scripts\pyinstaller.exe --noconfirm --clean yuedu.spec
;   powershell -ExecutionPolicy Bypass -File build_installer.ps1
;
; 安装包内容：
;   dist\阅读器\*                  程序本体（PySide6 + assets）
;   .jdk\*                         Temurin JRE 17（签名服务用）
;   vendor\unidbg-boot-server-*.jar 签名服务
;
; 安装向导里可以自己选择安装位置；安装后程序会把书架/缓存/导出
; 写在安装目录的 data\、out\ 下，所以安装时给该目录授予当前
; 用户组的修改权限（users-modify），普通权限运行也能读写。
; ============================================================

#define AppName "阅读器"
#define AppVersion "1.0.0"
#define AppExeName "阅读器.exe"
#define SignerJar "unidbg-boot-server-0.0.7.jar"

[Setup]
; 同一个 AppId 才能覆盖升级/正确卸载，不要随便改
AppId={{0910A6F6-723F-459E-8A91-F184CB1CEF62}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
AppPublisher={#AppName}
UninstallDisplayName={#AppName}
UninstallDisplayIcon={app}\{#AppExeName}
VersionInfoVersion=1.0.0.0
VersionInfoProductName={#AppName}
VersionInfoDescription={#AppName} 安装程序
VersionInfoOriginalFileName=阅读器-{#AppVersion}-安装程序.exe

; 默认装到 64 位 Program Files 下的 yuedu，向导里可以改
DefaultDirName={autopf}\yuedu
DefaultGroupName={#AppName}
DisableDirPage=no
DisableProgramGroupPage=yes
DisableWelcomePage=no
AllowNoIcons=yes

; 装到 Program Files 需要管理员权限（弹一次 UAC）
PrivilegesRequired=admin

; 64 位安装包
SetupArchitecture=x64
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible

; 安装界面与图标
SetupIconFile=assets\reader.ico
WizardStyle=modern

; 输出
OutputDir=dist\installer
OutputBaseFilename=阅读器-{#AppVersion}-安装程序
Compression=lzma2/normal
SolidCompression=no
CloseApplications=yes
RestartApplications=no

[Languages]
Name: "chinesesimplified"; MessagesFile: "compiler:Languages\ChineseSimplified.isl"

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式(&D)"; GroupDescription: "附加任务："; Flags: checkedonce

[Dirs]
; 程序运行时会在安装目录下写 data\、out\、vendor\*.log，
; 需要给普通用户修改权限（只授予这个安装目录）
Name: "{app}"; Permissions: users-modify

[Files]
Source: "dist\阅读器\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: ".jdk\*"; DestDir: "{app}\.jdk"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "vendor\{#SignerJar}"; DestDir: "{app}\vendor"; Flags: ignoreversion

[Icons]
; 安装到 Program Files 属于所有用户，快捷方式放在公共桌面 / 公共开始菜单
Name: "{group}\{#AppName}"; Filename: "{app}\{#AppExeName}"; WorkingDir: "{app}"; Comment: "本地小说阅读器"
Name: "{group}\卸载 {#AppName}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#AppExeName}"; WorkingDir: "{app}"; Comment: "本地小说阅读器"; Tasks: desktopicon

[Run]
Filename: "{app}\{#AppExeName}"; Description: "启动 {#AppName}"; Flags: nowait postinstall skipifsilent

[UninstallDelete]
; 程序运行产生的临时文件（用户数据 data\、out\ 在卸载时会单独询问）
Type: filesandordirs; Name: "{app}\target"
Type: files; Name: "{app}\vendor\signer-ui.log"
Type: files; Name: "{app}\data\signer.port"

[Code]
procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  AppDir: String;
begin
  if CurUninstallStep = usPostUninstall then
  begin
    AppDir := ExpandConstant('{app}');
    if UninstallSilent then
      Exit;
    if DirExists(AppDir + '\data') or DirExists(AppDir + '\out') then
    begin
      if MsgBox('是否同时删除书架、缓存和已导出的文件？' + #13#10#13#10 +
                '选择“是”：一并删除 data、out 等所有残留文件。' + #13#10 +
                '选择“否”：保留这些文件，以后重新安装还能继续用。',
                mbConfirmation, MB_YESNO or MB_DEFBUTTON2) = IDYES then
      begin
        DelTree(AppDir + '\data', True, True, True);
        DelTree(AppDir + '\out', True, True, True);
        DelTree(AppDir + '\target', True, True, True);
        DelTree(AppDir + '\vendor', True, True, True);
        DelTree(AppDir + '\.jdk', True, True, True);
        DelTree(AppDir + '\_internal', True, True, True);
        RemoveDir(AppDir);
      end;
    end;
  end;
end;
