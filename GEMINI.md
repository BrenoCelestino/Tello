# Regras do Workspace Tello (Isolamento Total, Windows PS 5.1 & Qualidade)

1. **Isolamento absoluto dentro do repositório:**
   - Nunca instalar pacotes globalmente (`npm install -g`, `pip` fora de `.venv`, `npx rea-agents setup` global) nem gravar caches/arquivos temporários fora de `C:\Users\breno\Desktop\Tello\`.
   - Em todo comando Python, usar `.\.venv\Scripts\python.exe` (ou carregar `. .\scripts\env.ps1` antes de Python/Node/JDK/Gradle/Android SDK/Apktool/REA).
   - Executar Gradle sempre com `--no-daemon`.
   - Ao encerrar qualquer tarefa ou teste, garantir que `0` processos Python da `.venv` ou Java/Gradle ficaram em execução e que `tello-web\media\` não contém resíduos de teste.

2. **Regras de sintaxe PowerShell 5.1 (Windows):**
   - Nunca usar `&&`; encadear comandos com `;`, `$ErrorActionPreference = 'Stop'` e checar `$LASTEXITCODE` após binários nativos.
   - Não passar blocos Python com chaves/aspas via `python -c "..."`; usar `@' ... '@ | .\.venv\Scripts\python.exe -` ou arquivo `.py`.
   - Nunca usar `>` para gravar JSON/UTF-8 no PowerShell 5.1 (gera UTF-16LE BOM); usar `| Out-File -Encoding utf8 <arquivo>`.

3. **Invariantes de arquitetura em `tello-web/` e Android:**
   - Importar `backend.server` deve ser livre de efeitos colaterais: iniciar sessões/threads do coletor apenas no `lifespan` do FastAPI; em testes, usar sempre `create_app(logs_dir=tmp_path / "logs")`.
   - Manter a interface web (`tello-web/frontend/`) 100% offline sem dependências externas de CDN.
   - Quando usar `modern-web-guidance` para UI, consultar com `npx.cmd -y modern-web-guidance@latest`.
   - Validar sempre JS com `node --check` e a suíte com `python -m pytest tello-web\tests -v` após a última edição.
   - Tratar `software\tello.apk` como somente leitura; copiar APKs Android finais para `dist\`.
