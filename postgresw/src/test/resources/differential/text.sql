--# group text fast
--# setup-from shop-setup.sql
--@ text-01 SAME
SELECT upper(name), lower(name), length(name) FROM customers WHERE id = 1
--@ text-02 SAME
SELECT substr('abcdef', 2, 3), substring('abcdef' FROM 3), substring('abcdef' FROM 2 FOR 2), left('abcdef', 2), right('abcdef', 2)
--@ text-03 SAME
SELECT 'a' || 'b' || 1, concat('a', NULL, 'b'), concat_ws('-', 'a', NULL, 'b')
--@ text-04 SAME
SELECT replace('hello world', 'o', '0'), translate('abc', 'ab', 'xy'), reverse('abc'), repeat('ab', 3)
--@ text-05 SAME
SELECT trim('  x  '), ltrim('  x'), rtrim('x  '), btrim('xxhixx', 'x'), trim(BOTH 'x' FROM 'xxhixx')
--@ text-06 SAME
SELECT lpad('7', 3, '0'), rpad('7', 3, '*'), lpad('abcd', 2)
--@ text-07 SAME
SELECT position('lo' IN 'hello'), strpos('hello', 'l'), position('z' IN 'hello')
--@ text-08 SAME
SELECT split_part('a,b,c', ',', 2), split_part('a,b,c', ',', 4), initcap('hello big world')
--@ text-09 SAME
SELECT name FROM customers WHERE name LIKE '%a%' ORDER BY id
--@ text-10 SAME
SELECT name FROM customers WHERE name ILIKE 'a%' OR name ILIKE '%Fring' ORDER BY id
--@ text-11 SAME
SELECT name FROM customers WHERE name NOT LIKE '%o%' ORDER BY id
--@ text-12 SAME
SELECT email FROM customers WHERE email ~ '^[a-d].*@example\.com$' ORDER BY id
--@ text-13 SAME
SELECT name FROM customers WHERE name ~* 'ADA' OR name !~ '[aeiou]' ORDER BY id
--@ text-14 SAME
SELECT regexp_replace('a1b22c333', '[0-9]+', '#', 'g'), regexp_replace('abc', 'b', 'X')
--@ text-15 REFUSED-EXPECTED issue:#479 the text function is refused with 0A000
SELECT (regexp_match('key=value', '(\w+)=(\w+)'))[2]
--@ text-16 SAME
SELECT format('%s has %s items', 'cart', 3), format('%I and %L', 'a b', 'it''s')
--@ text-17 SAME
SELECT ascii('A'), chr(66), md5('abc'), char_length('héllo'), octet_length('héllo')
--@ text-18 SAME
SELECT 'abc' < 'abd', 'a' < 'B', 'Z' < 'a', 'abc' = 'ABC', lower('ABC') = 'abc'
--@ text-19 SAME
SELECT string_to_array('a,b,c', ','), array_to_string(ARRAY['x', 'y'], '+')
--@ text-20 REFUSED-EXPECTED diff:Not built yet there is no char(n)
SELECT 'x'::varchar(3), 'abcdef'::varchar(3), 'abcdef'::char(3), length('abc  '::char(5))
--@ text-21 SAME
SELECT name, length(name) AS n FROM customers ORDER BY n DESC, name LIMIT 3
--@ text-22 SAME
SELECT sku, split_part(sku, '-', 1) AS prefix, split_part(sku, '-', 2)::int AS num FROM products ORDER BY id
--@ text-23 REFUSED-EXPECTED issue:#498 the construct is refused with 0A000
SELECT 'it''s', E'tab\there', $$dollar 'quoted'$$, U&'caf\00e9'
--@ text-24 SAME
SELECT quote_ident('Mixed Case'), quote_literal('it''s'), quote_nullable(NULL)
--@ text-25 REFUSED-EXPECTED issue:#479 the text function is refused with 0A000
SELECT starts_with('hello', 'he'), 'hello' ^@ 'he', 'abc' SIMILAR TO 'a%'
--@ text-26 SAME
SELECT substring('foobar' from 'o(.)b'), substring('foobar', 'o+'), substring('foobar' from 'x'), substring('foobar' from 'o.b'), substring('foobar' from '(x)?o')
--@ text-27 SAME
SELECT substring(name from '^[A-Z]'), substring(email, '@(.*)$'), substring(name, 2), substring(name from 2 for 2) FROM customers ORDER BY id
--@ text-28 SAME
SELECT substring(NULL::text, 'a'), substring('abc', NULL::text), substring('abc' from '\w+$')
--@ text-30 SAME
SELECT regexp_match('abc', 'b'), regexp_match('foobarbaz', '(bar)(beque)?'), regexp_match('abc', 'x'), regexp_match('ABC', 'b', 'i'), regexp_match('abc', '(a)(b)')
--@ text-31 SAME
SELECT regexp_match('abc', 'b', 'g')
--@ text-32 SAME
SELECT regexp_split_to_array('a,b', ','), regexp_split_to_array('a,b,', ','), regexp_split_to_array('abc', ''), regexp_split_to_array('a1b22c', '[0-9]+'), regexp_split_to_array('hello world  x', '\s+'), regexp_split_to_array('', ','), regexp_split_to_array(',a', ',')
--@ text-33 SAME
SELECT regexp_count('abab', 'ab'), regexp_count('abab', 'b', 3), regexp_count('aAa', 'a', 1, 'i'), regexp_count('abc', 'x'), regexp_count('abc', '')
--@ text-34 SAME
SELECT regexp_instr('abab', 'b'), regexp_instr('abab', 'b', 1, 2), regexp_instr('abab', 'b', 1, 1, 1), regexp_instr('abcd', '(b)(c)', 1, 1, 0, '', 2), regexp_instr('abab', 'x'), regexp_substr('abab', 'b'), regexp_substr('abcd', '(b)(c)', 1, 1, '', 2), regexp_substr('abab', 'b', 1, 2), regexp_substr('abab', 'x')
--@ text-35 SAME
SELECT overlay('abcdef' placing 'XX' from 2 for 2), overlay('abcdef' placing 'XX' from 2), overlay('abcdef' placing '' from 1 for 3), overlay('abcdef' placing 'Z' from 10), overlay('abc' placing 'X' from 2 for 0)
--@ text-36 SAME
SELECT quote_ident('a b'), quote_ident('abc'), quote_ident('Abc'), quote_ident('select'), quote_ident('a"b'), quote_ident(''), quote_ident('int'), quote_ident('_x1'), quote_literal('a'), quote_literal('it''s'), quote_literal('a\b'), quote_nullable(NULL), quote_nullable('x'), quote_literal(NULL)
--@ text-37 SAME
SELECT bit_length('abc'), bit_length('é'), bit_length(''::text), bit_length('\x0102'::bytea)
--@ text-38 SAME
SELECT encode('abc'::bytea, 'hex'), encode('abc'::bytea, 'base64'), encode('a\b'::bytea, 'escape'), encode('\x00ff'::bytea, 'escape'), decode('616263', 'hex'), decode('YWJj', 'base64'), decode('a\\bc', 'escape'), convert_from('abc'::bytea, 'UTF8'), convert_to('a', 'UTF8'), convert_from(convert_to('é', 'UTF8'), 'utf-8')
--@ text-39 SAME
SELECT sha256('a'::bytea), sha512('a'::bytea), sha256(''::bytea)
--@ text-40 SAME
SELECT decode('zz', 'hex')
--@ text-41 SAME
SELECT regexp_count('abc', 'b', 0)
--@ text-42 SAME
SELECT overlay('abc' placing 'X' from 0)
--@ text-43 SAME
SELECT regexp_match(NULL, 'a'), regexp_count('a', NULL), overlay('abc' placing NULL from 1), quote_ident(NULL), encode(NULL, 'hex')
