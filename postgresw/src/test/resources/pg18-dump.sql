SET statement_timeout = 0;
SET lock_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
SET transaction_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SELECT pg_catalog.set_config('search_path', '', false);
SET check_function_bodies = false;
SET xmloption = content;
SET client_min_messages = warning;
SET row_security = off;
SET default_tablespace = '';
SET default_table_access_method = heap;
CREATE TABLE public.author (
    id integer NOT NULL,
    name text NOT NULL
);
CREATE TABLE public.book (
    id integer NOT NULL,
    author_id integer NOT NULL,
    title text,
    pages integer,
    CONSTRAINT book_pages_check CHECK ((pages > 0))
);
CREATE VIEW public.titles AS
 SELECT a.name,
    b.title
   FROM (public.author a
     JOIN public.book b ON ((b.author_id = a.id)));
INSERT INTO public.author VALUES (1, 'Ann');
INSERT INTO public.author VALUES (2, 'Bo');
INSERT INTO public.book VALUES (1, 1, 'One', 10);
INSERT INTO public.book VALUES (2, 2, 'Two', 20);
ALTER TABLE ONLY public.author
    ADD CONSTRAINT author_pkey PRIMARY KEY (id);
ALTER TABLE ONLY public.book
    ADD CONSTRAINT book_pkey PRIMARY KEY (id);
CREATE INDEX book_title ON public.book USING btree (title);
ALTER TABLE ONLY public.book
    ADD CONSTRAINT book_author_id_fkey FOREIGN KEY (author_id) REFERENCES public.author(id);
