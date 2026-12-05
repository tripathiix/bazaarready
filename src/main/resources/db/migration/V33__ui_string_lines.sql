-- Page translations kept one line at a time, so a page that changes a few words ("Open now" to "Closed")
-- only sends those words to Claude; every other line comes straight from here.
create table ui_string_line (
    language    varchar(10)  not null,
    kind        varchar(10)  not null,
    hash        char(64)     not null,
    translated  text         not null,
    created_at  timestamptz  not null default now(),
    primary key (language, kind, hash)
);
