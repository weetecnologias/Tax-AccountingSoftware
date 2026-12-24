# Same PostgreSQL version as the database, so the dump tools always match.
FROM postgres:17.6-alpine
RUN apk add --no-cache age tzdata
COPY backup.sh /usr/local/bin/taxpilot-backup
RUN sed -i 's/\r$//' /usr/local/bin/taxpilot-backup && chmod 755 /usr/local/bin/taxpilot-backup
ENTRYPOINT ["taxpilot-backup"]
CMD ["daily"]
