use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::time::Duration;

use chrono::Utc;
use rusqlite::Connection;

/// Summary of a schema migration run.
#[derive(Debug, Clone, Default)]
pub struct MigrationReport {
    pub from_version: i64,
    pub to_version: i64,
    pub backup_path: Option<PathBuf>,
    pub tables_created: Vec<String>,
    pub columns_added: Vec<String>,
    pub indexes_created: Vec<String>,
    pub views_recreated: usize,
    pub triggers_recreated: usize,
    pub seeds_applied: usize,
}

#[derive(Debug, Clone)]
struct ColumnDef {
    name: String,
    definition: String,
}

#[derive(Debug, Clone)]
struct TableDef {
    name: String,
    sql: String,
    columns: Vec<ColumnDef>,
}

#[derive(Debug, Clone)]
struct NamedSql {
    name: String,
    sql: String,
}

#[derive(Debug, Default)]
struct ParsedSchema {
    tables: Vec<TableDef>,
    indexes: Vec<NamedSql>,
    views: Vec<NamedSql>,
    triggers: Vec<NamedSql>,
    seeds: Vec<String>,
}

/// Migrate `conn` from its current `PRAGMA user_version` to `target_version`.
///
/// - Refuses to start if `user_version > target_version`.
/// - On a brand-new empty DB (`user_version == 0` with no user tables), executes `schema_sql` in a transaction.
/// - On an existing older DB (`user_version < target_version`), creates a pre-migration backup under
///   `<data_dir>/backups/pre-v<target>-<ts>.sqlite3` via `rusqlite::backup`, then additively creates
///   missing tables, adds missing columns via `ALTER TABLE ADD COLUMN`, creates missing indexes,
///   drops and recreates all views and triggers, applies `INSERT OR IGNORE` seed rows, and updates
///   `PRAGMA user_version` — all in a single transaction.
pub fn migrate_to_target(
    conn: &mut Connection,
    db_path: &Path,
    schema_sql: &str,
    target_version: i64,
) -> anyhow::Result<MigrationReport> {
    let current_ver: i64 = conn.query_row("PRAGMA user_version", [], |r| r.get(0))?;
    if current_ver > target_version {
        anyhow::bail!(
            "database schema version {} is newer than supported version {} ({}); refusing to start",
            current_ver,
            target_version,
            db_path.display()
        );
    }
    if current_ver == target_version {
        return Ok(MigrationReport {
            from_version: current_ver,
            to_version: target_version,
            ..Default::default()
        });
    }

    let has_tables: bool = conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%')",
        [],
        |r| r.get(0),
    )?;

    if current_ver == 0 && !has_tables {
        let tx = conn.unchecked_transaction()?;
        tx.execute_batch(schema_sql)?;
        tx.execute_batch(&format!("PRAGMA user_version = {target_version};"))?;
        tx.commit()?;
        return Ok(MigrationReport {
            from_version: 0,
            to_version: target_version,
            ..Default::default()
        });
    }

    let parsed = parse_schema(schema_sql)?;
    let backup_path = create_backup(conn, db_path, target_version)?;
    tracing::info!(
        from_version = current_ver,
        to_version = target_version,
        backup = %backup_path.display(),
        "created pre-migration database backup"
    );

    let mut report = MigrationReport {
        from_version: current_ver,
        to_version: target_version,
        backup_path: Some(backup_path),
        ..Default::default()
    };

    let tx = conn.unchecked_transaction()?;

    // 1. Create missing tables.
    let existing_tables = query_sqlite_master_names(&tx, "table")?;
    for table in &parsed.tables {
        if !existing_tables.contains(&table.name.to_lowercase()) {
            tx.execute_batch(&ensure_semicolon(&table.sql))?;
            report.tables_created.push(table.name.clone());
        }
    }

    // 2. Add missing columns to existing tables.
    for table in &parsed.tables {
        if existing_tables.contains(&table.name.to_lowercase()) {
            let existing_cols = query_table_columns(&tx, &table.name)?;
            for col in &table.columns {
                if !existing_cols.contains(&col.name.to_lowercase()) {
                    let (alter_sql, warning) = build_alter_add_column(&table.name, col);
                    if let Some(msg) = warning {
                        tracing::warn!(table = %table.name, column = %col.name, "{msg}");
                    }
                    tx.execute_batch(&alter_sql)?;
                    report
                        .columns_added
                        .push(format!("{}.{}", table.name, col.name));
                }
            }
        }
    }

    // 3. Create missing indexes.
    let existing_indexes = query_sqlite_master_names(&tx, "index")?;
    for idx in &parsed.indexes {
        if !existing_indexes.contains(&idx.name.to_lowercase()) {
            tx.execute_batch(&ensure_semicolon(&idx.sql))?;
            report.indexes_created.push(idx.name.clone());
        }
    }

    // 4. Drop and recreate all triggers and views.
    for trig_name in query_sqlite_master_names_exact(&tx, "trigger")? {
        tx.execute_batch(&format!(
            "DROP TRIGGER IF EXISTS \"{}\";",
            escape_ident(&trig_name)
        ))?;
    }
    for view_name in query_sqlite_master_names_exact(&tx, "view")? {
        tx.execute_batch(&format!(
            "DROP VIEW IF EXISTS \"{}\";",
            escape_ident(&view_name)
        ))?;
    }
    for view in &parsed.views {
        tx.execute_batch(&ensure_semicolon(&view.sql))?;
        report.views_recreated += 1;
    }
    for trig in &parsed.triggers {
        tx.execute_batch(&ensure_semicolon(&trig.sql))?;
        report.triggers_recreated += 1;
    }

    // 5. Apply seed rows idempotently.
    for seed in &parsed.seeds {
        tx.execute_batch(&ensure_semicolon(seed))?;
        report.seeds_applied += 1;
    }

    // 6. Advance PRAGMA user_version inside the same transaction.
    tx.execute_batch(&format!("PRAGMA user_version = {target_version};"))?;
    tx.commit()?;

    tracing::info!(
        from_version = current_ver,
        to_version = target_version,
        tables_created = report.tables_created.len(),
        columns_added = report.columns_added.len(),
        indexes_created = report.indexes_created.len(),
        views_recreated = report.views_recreated,
        triggers_recreated = report.triggers_recreated,
        "database schema migration completed"
    );

    Ok(report)
}

fn create_backup(
    conn: &Connection,
    db_path: &Path,
    target_version: i64,
) -> anyhow::Result<PathBuf> {
    let data_dir = db_path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    let backup_dir = data_dir.join("backups");
    std::fs::create_dir_all(&backup_dir)?;

    let ts = Utc::now().format("%Y%m%dT%H%M%S%.3fZ").to_string();
    let mut backup_path = backup_dir.join(format!("pre-v{target_version}-{ts}.sqlite3"));
    let mut seq = 1u32;
    while backup_path.exists() {
        backup_path = backup_dir.join(format!("pre-v{target_version}-{ts}-{seq}.sqlite3"));
        seq += 1;
    }

    let mut dst = Connection::open(&backup_path)?;
    {
        let backup = rusqlite::backup::Backup::new(conn, &mut dst)?;
        backup.run_to_completion(100, Duration::from_millis(5), None)?;
    }
    Ok(backup_path)
}

fn query_sqlite_master_names(conn: &Connection, kind: &str) -> anyhow::Result<HashSet<String>> {
    let mut stmt = conn.prepare("SELECT name FROM sqlite_master WHERE type = ?1")?;
    let rows = stmt.query_map([kind], |r| r.get::<_, String>(0))?;
    let mut out = HashSet::new();
    for r in rows {
        out.insert(r?.to_lowercase());
    }
    Ok(out)
}

fn query_sqlite_master_names_exact(conn: &Connection, kind: &str) -> anyhow::Result<Vec<String>> {
    let mut stmt = conn.prepare("SELECT name FROM sqlite_master WHERE type = ?1")?;
    let rows = stmt.query_map([kind], |r| r.get::<_, String>(0))?;
    Ok(rows.collect::<Result<Vec<_>, _>>()?)
}

fn query_table_columns(conn: &Connection, table: &str) -> anyhow::Result<HashSet<String>> {
    let sql = format!("PRAGMA table_info(\"{}\")", escape_ident(table));
    let mut stmt = conn.prepare(&sql)?;
    let rows = stmt.query_map([], |r| r.get::<_, String>(1))?;
    let mut out = HashSet::new();
    for r in rows {
        out.insert(r?.to_lowercase());
    }
    Ok(out)
}

fn escape_ident(name: &str) -> String {
    name.replace('"', "\"\"")
}

fn ensure_semicolon(sql: &str) -> String {
    let trimmed = sql.trim();
    if trimmed.ends_with(';') {
        trimmed.to_string()
    } else {
        format!("{trimmed};")
    }
}

#[derive(Debug, Clone)]
struct Token {
    text: String,
    start: usize,
    end: usize,
    quoted: bool,
}

impl Token {
    fn is_kw(&self, kw: &str) -> bool {
        !self.quoted && self.text.eq_ignore_ascii_case(kw)
    }

    fn upper(&self) -> String {
        self.text.to_ascii_uppercase()
    }
}

/// Tokenize SQL respecting quotes, comments, and punctuation (does not emit comments/whitespace).
fn tokenize(sql: &str) -> Vec<Token> {
    let bytes = sql.as_bytes();
    let len = bytes.len();
    let mut i = 0;
    let mut out = Vec::new();

    while i < len {
        let b = bytes[i];
        // Whitespace
        if b.is_ascii_whitespace() {
            i += 1;
            continue;
        }
        // Line comment --
        if b == b'-' && i + 1 < len && bytes[i + 1] == b'-' {
            i += 2;
            while i < len && bytes[i] != b'\n' {
                i += 1;
            }
            continue;
        }
        // Block comment /* ... */
        if b == b'/' && i + 1 < len && bytes[i + 1] == b'*' {
            i += 2;
            while i + 1 < len && !(bytes[i] == b'*' && bytes[i + 1] == b'/') {
                i += 1;
            }
            i = (i + 2).min(len);
            continue;
        }
        // Quoted strings / identifiers
        if matches!(b, b'\'' | b'"' | b'`') {
            let quote = b;
            let start = i;
            i += 1;
            while i < len {
                if bytes[i] == quote {
                    if i + 1 < len && bytes[i + 1] == quote {
                        i += 2;
                        continue;
                    }
                    i += 1;
                    break;
                }
                i += 1;
            }
            out.push(Token {
                text: sql[start..i].to_string(),
                start,
                end: i,
                quoted: true,
            });
            continue;
        }
        // Bracketed identifier [...]
        if b == b'[' {
            let start = i;
            i += 1;
            while i < len && bytes[i] != b']' {
                i += 1;
            }
            if i < len {
                i += 1;
            }
            out.push(Token {
                text: sql[start..i].to_string(),
                start,
                end: i,
                quoted: true,
            });
            continue;
        }
        // Single-char punctuation
        if matches!(b, b'(' | b')' | b',' | b';' | b'.') {
            out.push(Token {
                text: sql[i..i + 1].to_string(),
                start: i,
                end: i + 1,
                quoted: false,
            });
            i += 1;
            continue;
        }
        // Word / number / operator
        let start = i;
        if b.is_ascii_alphanumeric() || b == b'_' || b == b'$' {
            while i < len
                && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_' || bytes[i] == b'$')
            {
                i += 1;
            }
        } else {
            // Advance one UTF-8 char
            let ch = sql[i..].chars().next().unwrap();
            i += ch.len_utf8();
        }
        out.push(Token {
            text: sql[start..i].to_string(),
            start,
            end: i,
            quoted: false,
        });
    }
    out
}

fn unquote_ident(tok: &Token) -> String {
    let s = tok.text.as_str();
    if tok.quoted && s.len() >= 2 {
        if s.starts_with('"') && s.ends_with('"') {
            return s[1..s.len() - 1].replace("\"\"", "\"");
        }
        if s.starts_with('`') && s.ends_with('`') {
            return s[1..s.len() - 1].replace("``", "`");
        }
        if s.starts_with('\'') && s.ends_with('\'') {
            return s[1..s.len() - 1].replace("''", "'");
        }
        if s.starts_with('[') && s.ends_with(']') {
            return s[1..s.len() - 1].to_string();
        }
    }
    s.to_string()
}

/// Split SQL script into individual statements, keeping `CREATE TRIGGER ... BEGIN ... END;` intact.
fn split_statements(sql: &str) -> Vec<String> {
    let tokens = tokenize(sql);
    let mut stmts = Vec::new();
    let mut stmt_start: Option<usize> = None;
    let mut in_trigger = false;
    let mut begin_depth: usize = 0;

    let mut i = 0;
    while i < tokens.len() {
        let tok = &tokens[i];
        if stmt_start.is_none() {
            if tok.text == ";" {
                i += 1;
                continue;
            }
            stmt_start = Some(tok.start);
            // Detect CREATE [TEMP|TEMPORARY] TRIGGER
            in_trigger = tok.is_kw("CREATE")
                && ((i + 1 < tokens.len() && tokens[i + 1].is_kw("TRIGGER"))
                    || (i + 2 < tokens.len()
                        && (tokens[i + 1].is_kw("TEMP") || tokens[i + 1].is_kw("TEMPORARY"))
                        && tokens[i + 2].is_kw("TRIGGER")));
            begin_depth = 0;
        } else if in_trigger {
            if tok.is_kw("BEGIN") {
                begin_depth += 1;
            } else if tok.is_kw("END") && begin_depth > 0 {
                begin_depth -= 1;
            }
        }

        if tok.text == ";" && (!in_trigger || begin_depth == 0) {
            if let Some(start) = stmt_start.take() {
                let s = sql[start..tok.end].trim().to_string();
                if !s.is_empty() {
                    stmts.push(s);
                }
            }
            in_trigger = false;
            begin_depth = 0;
        }
        i += 1;
    }

    if let Some(start) = stmt_start {
        let s = sql[start..].trim().to_string();
        if !s.is_empty() {
            stmts.push(s);
        }
    }
    stmts
}

fn parse_schema(schema_sql: &str) -> anyhow::Result<ParsedSchema> {
    let mut parsed = ParsedSchema::default();

    for stmt in split_statements(schema_sql) {
        let toks = tokenize(&stmt);
        if toks.is_empty() {
            continue;
        }
        if toks[0].is_kw("PRAGMA") || toks[0].is_kw("BEGIN") || toks[0].is_kw("COMMIT") {
            continue;
        }
        if toks[0].is_kw("INSERT") {
            parsed.seeds.push(stmt);
            continue;
        }
        if toks[0].is_kw("CREATE") {
            let mut idx = 1;
            if idx < toks.len() && (toks[idx].is_kw("TEMP") || toks[idx].is_kw("TEMPORARY")) {
                idx += 1;
            }
            if idx >= toks.len() {
                continue;
            }
            if toks[idx].is_kw("TABLE") {
                let name = extract_object_name(&toks, idx + 1)
                    .ok_or_else(|| anyhow::anyhow!("could not parse table name from: {stmt}"))?;
                let columns = parse_table_columns(&stmt, &toks)?;
                parsed.tables.push(TableDef {
                    name,
                    sql: stmt,
                    columns,
                });
                continue;
            }
            if toks[idx].is_kw("UNIQUE") && idx + 1 < toks.len() && toks[idx + 1].is_kw("INDEX") {
                let name = extract_object_name(&toks, idx + 2)
                    .ok_or_else(|| anyhow::anyhow!("could not parse index name from: {stmt}"))?;
                parsed.indexes.push(NamedSql { name, sql: stmt });
                continue;
            }
            if toks[idx].is_kw("INDEX") {
                let name = extract_object_name(&toks, idx + 1)
                    .ok_or_else(|| anyhow::anyhow!("could not parse index name from: {stmt}"))?;
                parsed.indexes.push(NamedSql { name, sql: stmt });
                continue;
            }
            if toks[idx].is_kw("VIEW") {
                let name = extract_object_name(&toks, idx + 1)
                    .ok_or_else(|| anyhow::anyhow!("could not parse view name from: {stmt}"))?;
                parsed.views.push(NamedSql { name, sql: stmt });
                continue;
            }
            if toks[idx].is_kw("TRIGGER") {
                let name = extract_object_name(&toks, idx + 1)
                    .ok_or_else(|| anyhow::anyhow!("could not parse trigger name from: {stmt}"))?;
                parsed.triggers.push(NamedSql { name, sql: stmt });
                continue;
            }
        }
        tracing::debug!(statement = %stmt, "ignoring unrecognized schema statement");
    }

    Ok(parsed)
}

fn extract_object_name(toks: &[Token], mut idx: usize) -> Option<String> {
    if idx + 2 < toks.len()
        && toks[idx].is_kw("IF")
        && toks[idx + 1].is_kw("NOT")
        && toks[idx + 2].is_kw("EXISTS")
    {
        idx += 3;
    }
    if idx >= toks.len() {
        return None;
    }
    // Skip optional schema prefix like main.foo
    if idx + 2 < toks.len() && toks[idx + 1].text == "." {
        idx += 2;
    }
    Some(unquote_ident(&toks[idx]))
}

fn parse_table_columns(stmt: &str, toks: &[Token]) -> anyhow::Result<Vec<ColumnDef>> {
    let Some(open_pos) = toks.iter().position(|t| t.text == "(") else {
        return Ok(Vec::new());
    };
    let mut depth = 0usize;
    let mut close_pos = None;
    for (idx, tok) in toks.iter().enumerate().skip(open_pos) {
        if tok.text == "(" {
            depth += 1;
        } else if tok.text == ")" {
            depth -= 1;
            if depth == 0 {
                close_pos = Some(idx);
                break;
            }
        }
    }
    let Some(close_pos) = close_pos else {
        anyhow::bail!("unbalanced parentheses in CREATE TABLE: {stmt}");
    };

    let body_start = toks[open_pos].end;
    let body_end = toks[close_pos].start;
    let body = &stmt[body_start..body_end];
    let body_toks = tokenize(body);

    let mut cols = Vec::new();
    let mut item_start_tok = 0usize;
    let mut d = 0usize;

    let mut flush = |slice: &[Token]| {
        let Some(first) = slice.first() else {
            return;
        };
        if !first.quoted {
            let kw = first.upper();
            if matches!(
                kw.as_str(),
                "PRIMARY" | "UNIQUE" | "CHECK" | "FOREIGN" | "CONSTRAINT"
            ) {
                return;
            }
        }
        let col_name = unquote_ident(first);
        let raw_start = first.start;
        let raw_end = slice.last().unwrap().end;
        let definition = body[raw_start..raw_end].trim().to_string();
        cols.push(ColumnDef {
            name: col_name,
            definition,
        });
    };

    for (idx, tok) in body_toks.iter().enumerate() {
        if tok.text == "(" {
            d += 1;
        } else if tok.text == ")" {
            d = d.saturating_sub(1);
        } else if tok.text == "," && d == 0 {
            flush(&body_toks[item_start_tok..idx]);
            item_start_tok = idx + 1;
        }
    }
    flush(&body_toks[item_start_tok..]);

    Ok(cols)
}

fn type_default_for_column(col: &ColumnDef) -> &'static str {
    let toks = tokenize(&col.definition);
    let mut ty = String::new();
    for tok in toks.iter().skip(1) {
        if tok.text == "(" {
            break;
        }
        if !tok.quoted {
            let u = tok.upper();
            if matches!(
                u.as_str(),
                "CONSTRAINT"
                    | "PRIMARY"
                    | "NOT"
                    | "NULL"
                    | "UNIQUE"
                    | "CHECK"
                    | "DEFAULT"
                    | "COLLATE"
                    | "REFERENCES"
                    | "GENERATED"
                    | "AS"
            ) {
                break;
            }
        }
        ty.push_str(&tok.upper());
        ty.push(' ');
    }
    if ty.contains("INT") {
        "0"
    } else if ty.contains("CHAR") || ty.contains("CLOB") || ty.contains("TEXT") {
        "''"
    } else if ty.contains("BLOB") {
        "X''"
    } else if ty.contains("REAL") || ty.contains("FLOA") || ty.contains("DOUB") {
        "0.0"
    } else {
        "0"
    }
}

/// Check if the token range of a DEFAULT value is a SQLite constant allowed by `ALTER TABLE ADD COLUMN`.
fn is_sqlite_constant_default(default_toks: &[Token]) -> bool {
    if default_toks.is_empty() {
        return false;
    }
    // Single literal token
    if default_toks.len() == 1 {
        let t = &default_toks[0];
        if t.quoted && (t.text.starts_with('\'') && t.text.ends_with('\'')) {
            return true;
        }
        if !t.quoted {
            let u = t.upper();
            if matches!(u.as_str(), "NULL" | "TRUE" | "FALSE") {
                return true;
            }
            if t.text.parse::<f64>().is_ok() {
                return true;
            }
        }
        return false;
    }
    // Signed numeric literal (+1, -1, -3.14)
    if default_toks.len() == 2
        && !default_toks[0].quoted
        && matches!(default_toks[0].text.as_str(), "+" | "-")
        && !default_toks[1].quoted
        && default_toks[1].text.parse::<f64>().is_ok()
    {
        return true;
    }
    // Blob literal X'...'
    if default_toks.len() == 2
        && !default_toks[0].quoted
        && default_toks[0].text.eq_ignore_ascii_case("X")
        && default_toks[1].quoted
        && default_toks[1].text.starts_with('\'')
    {
        return true;
    }
    false
}

/// Build a SQLite-compatible `ALTER TABLE <table> ADD COLUMN <def>` statement.
///
/// Handles SQLite's `ALTER TABLE ADD COLUMN` restrictions:
/// - Strips inline `PRIMARY KEY [AUTOINCREMENT]` and `UNIQUE` constraints.
/// - For `NOT NULL` without a constant `DEFAULT`, supplies a type-appropriate default and warns.
/// - For nullable columns with a non-constant `DEFAULT` (e.g. `CURRENT_TIMESTAMP`), drops the default and warns.
fn build_alter_add_column(table: &str, col: &ColumnDef) -> (String, Option<String>) {
    let def = col.definition.as_str();
    let toks = tokenize(def);
    let mut warnings = Vec::new();
    let mut remove_ranges: Vec<(usize, usize)> = Vec::new();

    let mut has_not_null = false;
    let mut default_span: Option<(usize, usize, bool)> = None; // (kw_start, val_end, is_const)

    let mut i = 1; // skip column name
    let mut depth = 0usize;
    while i < toks.len() {
        let tok = &toks[i];
        if tok.text == "(" {
            depth += 1;
            i += 1;
            continue;
        }
        if tok.text == ")" {
            depth = depth.saturating_sub(1);
            i += 1;
            continue;
        }
        if depth > 0 {
            i += 1;
            continue;
        }
        if tok.is_kw("NOT") && i + 1 < toks.len() && toks[i + 1].is_kw("NULL") {
            has_not_null = true;
            i += 2;
            continue;
        }
        if tok.is_kw("UNIQUE") {
            remove_ranges.push((tok.start, tok.end));
            warnings.push("stripped UNIQUE constraint for ALTER TABLE ADD COLUMN".to_string());
            i += 1;
            continue;
        }
        if tok.is_kw("PRIMARY") && i + 1 < toks.len() && toks[i + 1].is_kw("KEY") {
            let mut end_idx = i + 1;
            if end_idx + 1 < toks.len()
                && (toks[end_idx + 1].is_kw("ASC") || toks[end_idx + 1].is_kw("DESC"))
            {
                end_idx += 1;
            }
            if end_idx + 1 < toks.len() && toks[end_idx + 1].is_kw("AUTOINCREMENT") {
                end_idx += 1;
            }
            remove_ranges.push((tok.start, toks[end_idx].end));
            warnings.push("stripped PRIMARY KEY constraint for ALTER TABLE ADD COLUMN".to_string());
            i = end_idx + 1;
            continue;
        }
        if tok.is_kw("DEFAULT") && i + 1 < toks.len() {
            let kw_start = tok.start;
            let val_start_idx = i + 1;
            let val_end_idx = if toks[val_start_idx].text == "(" {
                let mut d = 0usize;
                let mut j = val_start_idx;
                while j < toks.len() {
                    if toks[j].text == "(" {
                        d += 1;
                    } else if toks[j].text == ")" {
                        d -= 1;
                        if d == 0 {
                            break;
                        }
                    }
                    j += 1;
                }
                j.min(toks.len() - 1)
            } else if !toks[val_start_idx].quoted
                && ((matches!(toks[val_start_idx].text.as_str(), "+" | "-")
                    && val_start_idx + 1 < toks.len())
                    || (toks[val_start_idx].text.eq_ignore_ascii_case("X")
                        && val_start_idx + 1 < toks.len()
                        && toks[val_start_idx + 1].quoted))
            {
                val_start_idx + 1
            } else {
                val_start_idx
            };
            let is_const = is_sqlite_constant_default(&toks[val_start_idx..=val_end_idx]);
            default_span = Some((kw_start, toks[val_end_idx].end, is_const));
            i = val_end_idx + 1;
            continue;
        }
        i += 1;
    }

    let mut extra_default: Option<&'static str> = None;
    match default_span {
        Some((start, end, false)) => {
            remove_ranges.push((start, end));
            if has_not_null {
                let ty_def = type_default_for_column(col);
                extra_default = Some(ty_def);
                warnings.push(format!(
                    "replaced non-constant DEFAULT on NOT NULL column with type default {ty_def}"
                ));
            } else {
                warnings
                    .push("dropped non-constant DEFAULT for ALTER TABLE ADD COLUMN".to_string());
            }
        }
        None if has_not_null => {
            let ty_def = type_default_for_column(col);
            extra_default = Some(ty_def);
            warnings.push(format!(
                "added type default {ty_def} for NOT NULL column without DEFAULT"
            ));
        }
        _ => {}
    }

    let mut clean_def = remove_byte_ranges(def, &remove_ranges);
    if let Some(ty_def) = extra_default {
        clean_def.push_str(&format!(" DEFAULT {ty_def}"));
    }

    let sql = format!(
        "ALTER TABLE \"{}\" ADD COLUMN {};",
        escape_ident(table),
        clean_def.trim()
    );
    let warning = if warnings.is_empty() {
        None
    } else {
        Some(warnings.join("; "))
    };
    (sql, warning)
}

fn remove_byte_ranges(input: &str, ranges: &[(usize, usize)]) -> String {
    if ranges.is_empty() {
        return input.to_string();
    }
    let mut sorted = ranges.to_vec();
    sorted.sort_by_key(|r| r.0);
    let mut out = String::with_capacity(input.len());
    let mut cursor = 0usize;
    for (s, e) in sorted {
        if s >= cursor && e <= input.len() {
            out.push_str(&input[cursor..s]);
            out.push(' ');
            cursor = e;
        }
    }
    out.push_str(&input[cursor..]);
    // Collapse excess ASCII whitespace outside quotes gently is not strictly needed for SQLite.
    out.trim().to_string()
}

/// Inspect the embedded schema count (used by unit tests to ensure full parser coverage).
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_all_schema_v87_objects() {
        let parsed = parse_schema(crate::db::SCHEMA_SQL).expect("parse schema_v87.sql");
        assert_eq!(parsed.tables.len(), 164, "expected 164 tables");
        assert_eq!(
            parsed.indexes.len(),
            82,
            "expected 82 indexes (68 + 14 unique)"
        );
        assert_eq!(parsed.views.len(), 1, "expected 1 view (personal_tracks)");
        assert_eq!(parsed.triggers.len(), 7, "expected 7 triggers");
        assert_eq!(parsed.seeds.len(), 10, "expected 10 seed rows");

        let ink = parsed
            .tables
            .iter()
            .find(|t| t.name == "book_pdf_ink")
            .expect("book_pdf_ink table");
        let col_names: Vec<&str> = ink.columns.iter().map(|c| c.name.as_str()).collect();
        assert_eq!(
            col_names,
            vec![
                "book_id",
                "user_id",
                "sha256",
                "page",
                "strokes_json",
                "version",
                "format"
            ]
        );
    }

    #[test]
    fn alter_column_handles_sqlite_restrictions() {
        let col_nn = ColumnDef {
            name: "title".to_string(),
            definition: "title TEXT NOT NULL".to_string(),
        };
        let (sql, warn) = build_alter_add_column("t", &col_nn);
        assert_eq!(
            sql,
            "ALTER TABLE \"t\" ADD COLUMN title TEXT NOT NULL DEFAULT '';"
        );
        assert!(warn.is_some());

        let col_ts = ColumnDef {
            name: "created_at".to_string(),
            definition: "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP".to_string(),
        };
        let (sql, warn) = build_alter_add_column("t", &col_ts);
        assert!(sql.contains("DEFAULT ''"), "got: {sql}");
        assert!(!sql.contains("CURRENT_TIMESTAMP"), "got: {sql}");
        assert!(warn.is_some());

        let col_nullable_ts = ColumnDef {
            name: "updated_at".to_string(),
            definition: "updated_at TEXT DEFAULT CURRENT_TIMESTAMP".to_string(),
        };
        let (sql, warn) = build_alter_add_column("t", &col_nullable_ts);
        assert!(!sql.contains("CURRENT_TIMESTAMP"), "got: {sql}");
        assert!(warn.is_some());

        let col_ok = ColumnDef {
            name: "format".to_string(),
            definition: "format TEXT NOT NULL DEFAULT 'google_ink_v1'".to_string(),
        };
        let (sql, warn) = build_alter_add_column("book_pdf_ink", &col_ok);
        assert_eq!(
            sql,
            "ALTER TABLE \"book_pdf_ink\" ADD COLUMN format TEXT NOT NULL DEFAULT 'google_ink_v1';"
        );
        assert!(warn.is_none());

        let col_unique = ColumnDef {
            name: "code".to_string(),
            definition: "code TEXT UNIQUE".to_string(),
        };
        let (sql, warn) = build_alter_add_column("t", &col_unique);
        assert!(!sql.to_uppercase().contains("UNIQUE"), "got: {sql}");
        assert!(warn.is_some());
    }

    #[test]
    fn refuses_future_schema_version() {
        let dir = tempfile::tempdir().unwrap();
        let db_path = dir.path().join("wildstring.sqlite3");
        let mut conn = Connection::open(&db_path).unwrap();
        conn.execute_batch("PRAGMA user_version = 88;").unwrap();
        let err = migrate_to_target(&mut conn, &db_path, crate::db::SCHEMA_SQL, 87)
            .expect_err("must refuse user_version > 87");
        assert!(
            err.to_string().contains("88") && err.to_string().contains("87"),
            "unexpected error: {err}"
        );
    }

    #[test]
    fn migrates_missing_not_null_column_and_creates_backup() {
        let dir = tempfile::tempdir().unwrap();
        let db_path = dir.path().join("wildstring.sqlite3");
        let mut conn = Connection::open(&db_path).unwrap();
        conn.execute_batch(
            "CREATE TABLE users (id TEXT PRIMARY KEY, username TEXT NOT NULL);
             INSERT INTO users(id, username) VALUES ('u1', 'alice');
             PRAGMA user_version = 80;",
        )
        .unwrap();

        let report = migrate_to_target(&mut conn, &db_path, crate::db::SCHEMA_SQL, 87)
            .expect("migration succeeds");
        assert_eq!(report.from_version, 80);
        assert_eq!(report.to_version, 87);
        let backup = report.backup_path.expect("backup created");
        assert!(backup.exists(), "backup file must exist");
        assert!(backup.parent().unwrap().ends_with("backups"));

        let uname: String = conn
            .query_row("SELECT username FROM users WHERE id='u1'", [], |r| r.get(0))
            .unwrap();
        assert_eq!(uname, "alice");
        let ver: i64 = conn
            .query_row("PRAGMA user_version", [], |r| r.get(0))
            .unwrap();
        assert_eq!(ver, 87);
        let integrity: String = conn
            .query_row("PRAGMA integrity_check", [], |r| r.get(0))
            .unwrap();
        assert_eq!(integrity, "ok");
    }

    #[test]
    fn parses_libraries_quirky_comma_layout() {
        let parsed = parse_schema(crate::db::SCHEMA_SQL).unwrap();
        let libs = parsed
            .tables
            .iter()
            .find(|t| t.name == "libraries")
            .expect("libraries table");
        let cols: Vec<&str> = libs.columns.iter().map(|c| c.name.as_str()).collect();
        assert!(cols.contains(&"id"));
        assert!(cols.contains(&"root"));
        assert!(cols.contains(&"name"));
        assert!(cols.contains(&"enabled"));
        assert!(cols.contains(&"version"));
        assert!(cols.contains(&"default_access"));
        assert!(cols.contains(&"storage_mode"));
        assert!(cols.contains(&"storage_backend"));
    }
}
