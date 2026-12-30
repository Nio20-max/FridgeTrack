## Beschreibung / Description

<!-- Was ändert sich und warum? / What changes and why? -->

## Verifizierung / Verification

<!-- Exakte Befehle + Ausgabe, z. B. pytest, node --check, git diff --check, ./gradlew assembleDebug -->
```text

```

## Checkliste / Checklist

- [ ] Keine Secrets, Tokens oder persönlichen Daten in Code, Logs oder Diff / No secrets, tokens or personal data in code, logs or diff
- [ ] `pytest -q backend/test_api.py` bestanden (bei Backend-Änderungen) / passing (for backend changes)
- [ ] `node --check web/app.js` und `node --check website/app.js` bestanden (bei JS-Änderungen) / passing (for JS changes)
- [ ] `git diff --check` bestanden / passing
- [ ] Self-Hosting-Modus ohne Login (`FRIDGETRACK_AUTH_MODE=off`) bleibt funktionsfähig / no-login self-hosted mode still works
- [ ] Gehosteter Konten-Modus (`accounts`) und Tenant-Isolation bleiben intakt / accounts mode & tenant isolation intact
- [ ] Docs/CHANGELOG bei Nutzungsänderung aktualisiert / docs & CHANGELOG updated if behaviour changed
- [ ] Keine Änderung an `FRIDGETRACK_AUTH_MODE`-Fail-Closed- oder SSRF-Schutz / no weakening of fail-closed auth config or SSRF protections

## Verwandte Issues / Related issues

<!-- z. B. Closes #123 -->
