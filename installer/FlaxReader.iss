#define AppName "Flax Reader"
#define AppVersion "2.6.0"
#define AppPublisher "Agastya Shenoy"
#define AppURL "https://github.com/AgastyaShenoy/flax-reader"
#define AppExeName "FlaxReader.exe"

[Setup]
AppId={{8E3C6B4D-2C5A-4A7B-9F1E-5D6B7C8A9E2F}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
AppPublisher={#AppPublisher}
AppPublisherURL={#AppURL}
AppSupportURL={#AppURL}/issues
AppUpdatesURL={#AppURL}/releases
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog
DefaultDirName={autopf}\{#AppName}
DefaultGroupName={#AppName}
AllowNoIcons=yes
LicenseFile=..\LICENSE
OutputDir=..\dist
OutputBaseFilename=flax-reader-v{#AppVersion}-windows-x64-setup
SetupIconFile=flax-reader.ico
UninstallDisplayIcon={app}\flax-reader.ico
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ChangesAssociations=yes
DisableProgramGroupPage=yes

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"
Name: "assoc_flaxsync"; Description: "Associate .flaxsync backup/sync bundles with {#AppName}"; GroupDescription: "File associations:"
Name: "assoc_epub"; Description: "Associate .epub files with {#AppName}"; GroupDescription: "File associations:"; Flags: unchecked

[Files]
Source: "..\target\release\ao3reader-native.exe"; DestDir: "{app}"; DestName: "{#AppExeName}"; Flags: ignoreversion
Source: "flax-reader.ico"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{autoprograms}\{#AppName}"; Filename: "{app}\{#AppExeName}"; IconFilename: "{app}\flax-reader.ico"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#AppExeName}"; IconFilename: "{app}\flax-reader.ico"; Tasks: desktopicon

[Registry]
; Your library and settings in %APPDATA%\ao3reader are intentionally preserved on upgrade and uninstall.
Root: HKA; Subkey: "Software\Classes\.flaxsync\OpenWithProgids"; ValueType: string; ValueName: "FlaxReader.flaxsync"; ValueData: ""; Flags: uninsdeletevalue; Tasks: assoc_flaxsync
Root: HKA; Subkey: "Software\Classes\FlaxReader.flaxsync"; ValueType: string; ValueName: ""; ValueData: "Flax Reader Sync Bundle"; Flags: uninsdeletekey; Tasks: assoc_flaxsync
Root: HKA; Subkey: "Software\Classes\FlaxReader.flaxsync\DefaultIcon"; ValueType: string; ValueName: ""; ValueData: "{app}\flax-reader.ico,0"; Tasks: assoc_flaxsync
Root: HKA; Subkey: "Software\Classes\FlaxReader.flaxsync\shell\open\command"; ValueType: string; ValueName: ""; ValueData: """{app}\{#AppExeName}"" ""%1"""; Tasks: assoc_flaxsync

Root: HKA; Subkey: "Software\Classes\.epub\OpenWithProgids"; ValueType: string; ValueName: "FlaxReader.epub"; ValueData: ""; Flags: uninsdeletevalue; Tasks: assoc_epub
Root: HKA; Subkey: "Software\Classes\FlaxReader.epub"; ValueType: string; ValueName: ""; ValueData: "EPUB eBook"; Flags: uninsdeletekey; Tasks: assoc_epub
Root: HKA; Subkey: "Software\Classes\FlaxReader.epub\DefaultIcon"; ValueType: string; ValueName: ""; ValueData: "{app}\flax-reader.ico,0"; Tasks: assoc_epub
Root: HKA; Subkey: "Software\Classes\FlaxReader.epub\shell\open\command"; ValueType: string; ValueName: ""; ValueData: """{app}\{#AppExeName}"" ""%1"""; Tasks: assoc_epub

[Run]
Filename: "{app}\{#AppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(AppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent
