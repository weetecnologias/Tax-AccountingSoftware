#!/bin/sh
# Encrypted backups of the database and the document store.
#   daily            one backup each day at BACKUP_AT (the default)
#   now              one backup now
#   verify           restores the newest backup into a scratch database, compares it, and removes it again; needs the private key at /key
#   restore <stamp>  restores into the empty database and document store; needs the private key at /key
set -eu
set -o pipefail
umask 077
cd /backups

now() {
    rm -f ./*.part
    stamp=$(date +%Y%m%d-%H%M%S)
    # The database first: every document it mentions is then already in the store.
    pg_dump --format=custom --no-password | age -r "$BACKUP_RECIPIENT" > "db-$stamp.age.part"
    tar -C /documents -cf - . | age -r "$BACKUP_RECIPIENT" > "documents-$stamp.age.part"
    mv "documents-$stamp.age.part" "documents-$stamp.age"
    mv "db-$stamp.age.part" "db-$stamp.age"
    sha256sum "db-$stamp.age" "documents-$stamp.age" > "$stamp.sha256"
    # Old ones go only after a new one is complete.
    find . -maxdepth 1 -type f \( -name 'db-*' -o -name 'documents-*' -o -name '*.sha256' \) -mtime "+${KEEP_DAYS:-35}" -delete
    echo "Backup $stamp done: $(du -ch "db-$stamp.age" "documents-$stamp.age" | tail -1 | cut -f1)"
}

unpack_db() { # stamp, database
    # Rights in the dump name this role, and roles are not part of a dump.
    psql -qd "$2" -c "do \$\$ begin if not exists (select 1 from pg_roles where rolname = 'taxpilot_app') then create role taxpilot_app nologin nobypassrls; end if; end \$\$"
    age -d -i /key "db-$1.age" | pg_restore --exit-on-error --no-owner -d "$2"
}

figures() { # number of tables, rows and the schema version
    psql -qAtd "$1" -c "select count(*) || ' tables, ' || coalesce(sum((xpath('/row/c/text()', query_to_xml(format('select count(*) c from public.%I', tablename), false, true, '')))[1]::text::bigint), 0) || ' rows, schema ' || (select max(version::int) from flyway_schema_history) from pg_tables where schemaname = 'public'"
}

case "${1:-daily}" in
now) now ;;
daily)
    while true; do
        wait=$(( $(date -d "$(date +%Y-%m-%d) ${BACKUP_AT:-01:30}" +%s) - $(date +%s) ))
        [ "$wait" -gt 0 ] || wait=$((wait + 86400))
        sleep "$wait"
        # As a program of its own: inside "||" the shell would carry on after a failed step.
        "$0" now || echo "BACKUP FAILED at $(date)" >&2
        sleep 60
    done ;;
verify)
    stamp=$(ls db-*.age | sort | tail -1 | sed 's/^db-//; s/\.age$//')
    sha256sum -c "$stamp.sha256"
    scratch=taxpilot_restore_check
    dropdb --if-exists "$scratch"
    createdb "$scratch"
    trap 'dropdb --if-exists --force "$scratch"' EXIT
    unpack_db "$stamp" "$scratch"
    files=$(age -d -i /key "documents-$stamp.age" | tar -tf - | grep -vc '/$' || true)
    echo "Backup $stamp restored: $(figures "$scratch"), $files document files"
    echo "Database now:          $(figures "$PGDATABASE"), $(find /documents -type f | wc -l) document files" ;;
restore)
    stamp=${2:?give the time stamp of the backup, for example 20261224-013000}
    sha256sum -c "$stamp.sha256"
    [ "$(psql -qAt -c "select count(*) from pg_tables where schemaname = 'public'")" = 0 ] || { echo "The database is not empty. Nothing was changed." >&2; exit 1; }
    [ -z "$(ls -A /documents)" ] || { echo "The document store is not empty. Nothing was changed." >&2; exit 1; }
    unpack_db "$stamp" "$PGDATABASE"
    age -d -i /key "documents-$stamp.age" | tar -C /documents -xpf -
    echo "Restored $stamp: $(figures "$PGDATABASE"), $(find /documents -type f | wc -l) document files" ;;
*) echo "Use: daily | now | verify | restore <stamp>" >&2; exit 2 ;;
esac
