-- Synthetic data. Every value is computed from a row number.
create table customer (id int primary key, tier int not null);
create table orders (id int primary key, customer_id int not null, placed_on date not null);
create table order_line (order_id int not null, line_no int not null, quantity int not null,
                         unit_cents int not null, primary key (order_id, line_no));
create table saved_quote (request_id text not null, payable bigint not null);
insert into customer select n, n % 3 from generate_series(1, 2000) n;
insert into orders select n, 1 + (n::bigint * 7919) % 2000, date '2026-01-01' + (n % 300) from generate_series(1, 60000) n;
insert into order_line select o, l, 1 + (o * 3 + l) % 5, 100 + (o::bigint * 31 + l * 17) % 9000
  from generate_series(1, 60000) o, generate_series(1, 3) l;
create index on orders (customer_id, placed_on desc, id desc);
vacuum analyze;
