/*
 * Copyright © 2021-present Arcade Data Ltd (info@arcadedata.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * SPDX-FileCopyrightText: 2021-present Arcade Data Ltd (info@arcadedata.com)
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * Parser of the postgresql language, written from the structure of the grammar of PostgreSQL (src/backend/parser/gram.y) for
 * the subset the language reads: SELECT with joins, WHERE, GROUP BY, HAVING, ORDER BY, LIMIT and OFFSET, and EXPLAIN of one.
 *
 * How it follows gram.y:
 *  - The rules keep the names and the shape of gram.y: select_clause, target_el, table_ref, joined_table, a_expr, b_expr,
 *    c_expr, func_application, case_expr, Typename and the others. A_expr is one left recursive rule, listed from the
 *    tightest operator to the loosest as the precedence table of PostgreSQL (section 4.1.6 of the manual): the order of its
 *    alternatives is that table.
 *  - The four keyword classes of PostgreSQL decide where a keyword may be a name: an unreserved keyword is a name anywhere,
 *    a column name keyword is a column name but not a function or type name, a type or function name keyword is a function or
 *    type name but not a column name, and a reserved keyword is a name only after a dot or AS. The lists at the end of this
 *    file are generated from src/include/parser/kwlist.h of PostgreSQL 18, with the bare label list for aliases without AS.
 *
 * What it does with PostgreSQL syntax the subset does not cover: a rule whose name starts with "unsupported" matches the
 * first words of such a construct (a subquery, WITH, RIGHT JOIN, a window function, any statement that is not a SELECT, and so
 * on). It does not parse the rest. The Java side records the first such rule and reports it as SQLSTATE 0A000 with its line
 * and column, unless a real syntax error comes before it, which is SQLSTATE 42601. A construct that is not PostgreSQL syntax is
 * never matched by such a rule, so it is a syntax error, as in PostgreSQL.
 */
parser grammar PostgreSQLParser;

options {
  tokenVocab = PostgreSQLLexer;
}

// ============================================================================
// STATEMENTS
// ============================================================================

root
  : stmt EOF
  ;

// a type name and nothing after it, for a text that names a type: 'int4[]'::regtype
typeNameOnly
  : typename EOF
  ;

stmt
  : selectStmt SEMI?       # selectCommand
  | insertStmt SEMI?       # insertCommand
  | updateStmt SEMI?       # updateCommand
  | deleteStmt SEMI?       # deleteCommand
  | mergeStmt SEMI?        # mergeCommand
  | transactionStmt SEMI?  # transactionCommand
  | explainStmt SEMI?      # explainCommand
  | createTableStmt SEMI?  # createTableCommand
  | createIndexStmt SEMI?  # createIndexCommand
  | createExtensionStmt SEMI?  # createExtensionCommand
  | createViewStmt SEMI?   # createViewCommand
  | createTypeStmt SEMI?   # createTypeCommand
  | createSequenceStmt SEMI?   # createSequenceCommand
  | alterOwnerStmt SEMI?   # alterOwnerCommand
  | alterSequenceStmt SEMI?    # alterSequenceCommand
  | alterRenameStmt SEMI?     # alterRenameCommand
  | alterTypeStmt SEMI?    # alterTypeCommand
  | alterTableStmt SEMI?   # alterTableCommand
  | dropStmt SEMI?         # dropCommand
  | truncateStmt SEMI?     # truncateCommand
  | commentStmt SEMI?      # commentCommand
  | vacuumStmt SEMI?       # vacuumCommand
  | analyzeStmt SEMI?      # analyzeCommand
  | declareStmt SEMI?      # declareCommand
  | fetchStmt SEMI?        # fetchCommand
  | closeStmt SEMI?        # closeCommand
  | DISCARD SEQUENCES SEMI?   # discardSequencesCommand
  // fork issue #958
  | SET CONSTRAINTS (ALL | names+=qualifiedName (COMMA names+=qualifiedName)*) timing=(DEFERRED | IMMEDIATE) SEMI?   # setConstraintsCommand
  | unsupportedTransactionStmt skipRest SEMI?   # unsupportedTransactionCommand
  | unsupportedStatement skipRest SEMI?   # unsupportedCommand
  | SEMI?                  # emptyCommand
  ;

explainStmt
  : EXPLAIN explainOptions? selectStmt
  | EXPLAIN explainOptions? writeStmt
  | EXPLAIN explainOptions? mergeStmt
  | EXPLAIN unsupportedExplainOption skipRest
  | EXPLAIN explainOptions? unsupportedStatement skipRest
  | EXPLAIN explainOptions? unsupportedExplainedCreate skipRest
  ;

// the options that AstBuilder reads; a parenthesised query starts with a reserved word or a parenthesis, never with a name
explainOptions
  : VERBOSE
  | LPAREN options+=utilityOption (COMMA options+=utilityOption)* RPAREN
  ;

writeStmt
  : insertStmt
  | updateStmt
  | deleteStmt
  ;

unsupportedExplainOption
  : ANALYZE
  | ANALYSE
  ;

// the first words of every other statement of PostgreSQL (WITH, VALUES, TABLE and a parenthesised query start a selectStmt)
unsupportedStatement
  // ALTER of anything but a table, which alterTableStmt reads
  : ALTER ~TABLE | CALL | CHECKPOINT | CLUSTER | COMMENT ON ~(TABLE | COLUMN | VIEW | INDEX | SEQUENCE | CONSTRAINT) | COPY
  // CREATE of anything but a table, an index or an extension, which createTableStmt, createIndexStmt and createExtensionStmt
  // read
  | CREATE ~(TABLE | TEMP | TEMPORARY | UNLOGGED | LOCAL | GLOBAL | INDEX | UNIQUE | EXTENSION | VIEW | OR | TYPE | SEQUENCE)
  | CREATE OR REPLACE ~(VIEW | TEMP | TEMPORARY)
  // CREATE TYPE of anything but an enum, which createTypeStmt reads: a composite, a range, a base type, and a shell. A malformed
  // enum is a syntax error
  | CREATE TYPE qualifiedName ~AS
  | CREATE TYPE qualifiedName AS ~ENUM
  | CREATE TYPE qualifiedName EOF
  // DROP of anything but a table, an index or a view, which dropStmt reads
  | DEALLOCATE | DISCARD ~SEQUENCES | DO | DROP ~(TABLE | INDEX | VIEW | TYPE | SEQUENCE) | EXECUTE | GRANT | IMPORT | LISTEN | LOAD
  | LOCK | NOTIFY | PREPARE | REASSIGN | REFRESH | REINDEX | RESET | REVOKE
  | SECURITY | SET | SHOW | UNLISTEN
  ;

// ============================================================================
// DECLARE, FETCH, MOVE and CLOSE of a cursor (DeclareCursorStmt, FetchStmt and ClosePortalStmt of gram.y), fork issue #392
// ============================================================================

declareStmt
  : DECLARE name=colId options+=cursorOption* CURSOR hold=cursorHold? FOR selectStmt
  ;

cursorOption
  : BINARY
  | INSENSITIVE
  | ASENSITIVE
  | SCROLL
  | NO SCROLL
  ;

cursorHold
  : WITH HOLD
  | WITHOUT HOLD
  ;

// FETCH and MOVE: a direction, then FROM or IN and the cursor; the direction and the FROM or IN may each be left out, as in gram.y
fetchStmt
  : verb=(FETCH | MOVE) direction=fetchDirection (FROM | IN) name=colId
  | verb=(FETCH | MOVE) direction=fetchDirection name=colId
  | verb=(FETCH | MOVE) (FROM | IN) name=colId
  | verb=(FETCH | MOVE) name=colId
  ;

fetchDirection
  : NEXT                                    # directionNext
  | PRIOR                                   # directionPrior
  | FIRST                                   # directionFirst
  | LAST                                    # directionLast
  | ABSOLUTE count=signedCount              # directionAbsolute
  | RELATIVE count=signedCount              # directionRelative
  | count=signedCount                       # directionCount
  | ALL                                     # directionAll
  | FORWARD                                 # directionForward
  | FORWARD count=signedCount               # directionForwardCount
  | FORWARD ALL                             # directionForwardAll
  | BACKWARD                                # directionBackward
  | BACKWARD count=signedCount              # directionBackwardCount
  | BACKWARD ALL                            # directionBackwardAll
  ;

signedCount
  : (PLUS | MINUS)? ICONST
  ;

closeStmt
  : CLOSE name=colId
  | CLOSE ALL
  ;

// ============================================================================
// TRUNCATE (TruncateStmt of gram.y), VACUUM and ANALYZE (VacuumStmt and AnalyzeStmt), fork issue #386
// ============================================================================

// CommentStmt of gram.y for what the language keeps a comment of (fork issue #852)
commentStmt
  : COMMENT ON (kind=(TABLE | COLUMN | VIEW | INDEX | SEQUENCE) object=qualifiedName
      | kind=CONSTRAINT constraint=colId ON object=qualifiedName) IS (sconst | NULL)
  ;

truncateStmt
  : TRUNCATE TABLE? tables+=relationExpr (COMMA tables+=relationExpr)* (identity=(RESTART | CONTINUE) IDENTITY)?
    behavior=(CASCADE | RESTRICT)?
  ;

vacuumStmt
  : VACUUM LPAREN options+=utilityOption (COMMA options+=utilityOption)* RPAREN (targets+=vacuumTarget (COMMA targets+=vacuumTarget)*)?
  | VACUUM FULL? FREEZE? VERBOSE? analyze=(ANALYZE | ANALYSE)? (targets+=vacuumTarget (COMMA targets+=vacuumTarget)*)?
  ;

analyzeStmt
  : (ANALYZE | ANALYSE) LPAREN options+=utilityOption (COMMA options+=utilityOption)* RPAREN
    (targets+=vacuumTarget (COMMA targets+=vacuumTarget)*)?
  | (ANALYZE | ANALYSE) VERBOSE? (targets+=vacuumTarget (COMMA targets+=vacuumTarget)*)?
  ;

// a table and the columns to analyze: vacuum_relation of gram.y
vacuumTarget
  : relationExpr (LPAREN columns+=colId (COMMA columns+=colId)* RPAREN)?
  ;

// utility_option_elem of gram.y: a name, and a boolean, a word, a string, or a number
utilityOption
  : name=utilityOptionName (TRUE | FALSE | ON | colId | typeFuncNameKeyword | SCONST | (PLUS | MINUS)? (ICONST | FCONST))?
  ;

utilityOptionName
  : colId
  | typeFuncNameKeyword
  | ANALYZE
  | ANALYSE
  ;

unsupportedExplainedCreate
  : CREATE (TABLE | TEMP | TEMPORARY | UNLOGGED | LOCAL | GLOBAL | INDEX | UNIQUE)
  ;

// ============================================================================
// CREATE TABLE (CreateStmt of gram.y), fork issue #118. Every other form of the statement that PostgreSQL has starts with
// words that a rule named unsupported... matches, so it is 0A000 at those words and a text that PostgreSQL cannot read is 42601
// ============================================================================

createTableStmt
  : CREATE unsupportedTableKind skipRest
  | CREATE TABLE (IF NOT EXISTS)? table=qualifiedName createTableBody
  ;

unsupportedTableKind
  : TEMP | TEMPORARY | UNLOGGED | LOCAL | GLOBAL
  ;

createTableBody
  : LPAREN (items+=tableElement (COMMA items+=tableElement)*)? RPAREN (WITH reloptions)? (unsupportedTableOption skipRest)?  # createTableElements
  | unsupportedTableForm skipRest                                                                       # createTableOtherForm
  // CREATE TABLE AS (CreateAsStmt of gram.y), fork issue #486: the columns take their names, then their types, from the query
  | (LPAREN names+=colId (COMMA names+=colId)* RPAREN)? AS body=selectStmt (WITH NO? DATA)?               # createTableAs
  // the query of a prepared statement, which the language does not have
  | (LPAREN colId (COMMA colId)* RPAREN)? AS unsupportedExecute skipRest                               # createTableExecute
  ;

// OF a type, PARTITION OF a table, and the options of CREATE TABLE ... AS
unsupportedTableForm
  : OF
  | PARTITION OF
  | USING
  | WITH
  | WITHOUT
  | ON
  | TABLESPACE
  | LPAREN colId (COMMA colId)* RPAREN (ON | USING | WITH | WITHOUT | TABLESPACE)
  ;

unsupportedExecute
  : EXECUTE
  ;

unsupportedTableOption
  : INHERITS | PARTITION | USING | WITH | WITHOUT | ON | TABLESPACE
  ;

tableElement
  : column=colId typename constraints+=columnOption*   # columnElement
  | tableConstraint                                # constraintElement
  | unsupportedTableElement skipRest               # otherElement
  ;

unsupportedTableElement
  : LIKE
  ;

columnOption
  : (CONSTRAINT constraintName=colId)? columnConstraintElem
  ;

columnConstraintElem
  : NOT NULL                                # notNullConstraint
  | NULL                                    # nullConstraint
  | UNIQUE (NULLS DISTINCT)?                # uniqueColumnConstraint
  | PRIMARY KEY                             # primaryKeyColumnConstraint
  | DEFAULT bExpr                           # defaultConstraint
  | REFERENCES references                   # referencesColumnConstraint
  // a check constraint, fork issue #227
  | CHECK LPAREN aExpr RPAREN               # checkColumnConstraint
  // an identity column, fork issue #221
  | GENERATED generatedWhen AS IDENTITY (LPAREN identityOptions+=identityOption+ RPAREN)?   # identityColumnConstraint
  // a generated column, fork issue #972; VIRTUAL, the default of PostgreSQL 18, is refused
  | GENERATED generatedWhen AS LPAREN aExpr RPAREN generatedKind=(STORED | VIRTUAL)?  # generatedColumnConstraint
  // a collation that orders as this language does (fork issue 924)
  | COLLATE qualifiedName                   # collateColumnConstraint
  | constraintAttribute                     # attributeColumnConstraint
  | unsupportedColumnConstraint skipRest    # otherColumnConstraint
  ;

unsupportedColumnConstraint
  : STORAGE | COMPRESSION | OPTIONS | ENFORCED | NO | NULLS | WITH | USING | NOT ENFORCED
  ;

// ConstraintAttr of gram.y, of a column or a table constraint (fork issue #958)
constraintAttribute
  : NOT? DEFERRABLE
  | INITIALLY (DEFERRED | IMMEDIATE)
  ;

generatedWhen
  : ALWAYS       # generatedAlways
  | BY DEFAULT   # generatedByDefault
  ;

// the options of the sequence of an identity column: those of CREATE SEQUENCE, and SEQUENCE NAME, which pg_dump writes. The tree
// builder takes what a counter of a column holds
identityOption
  : SEQUENCE NAME sequenceName=qualifiedName        # identitySequenceName
  | sequenceOption                                  # identitySequenceOption
  ;

signedInteger
  : (PLUS | MINUS)? ICONST
  ;

references
  : table=qualifiedName (LPAREN columns+=colId (COMMA columns+=colId)* RPAREN)? actions+=referenceOption*
  ;

referenceOption
  : ON DELETE referenceAction                 # onDeleteOption
  | ON UPDATE referenceAction                 # onUpdateOption
  | unsupportedReferenceOption skipRest       # otherReferenceOption
  ;

unsupportedReferenceOption
  : MATCH
  ;

referenceAction
  : NO ACTION                                                  # noAction
  | RESTRICT                                                   # restrictAction
  | CASCADE                                                    # cascadeAction
  | SET NULL (LPAREN colId (COMMA colId)* RPAREN)?             # setNullAction
  | SET DEFAULT (LPAREN colId (COMMA colId)* RPAREN)?          # setDefaultAction
  ;

tableConstraint
  : (CONSTRAINT constraintName=colId)? tableConstraintElem (constraintAttribute | NOT notValid=VALID)* (unsupportedConstraintOption skipRest)?
  ;

tableConstraintElem
  : UNIQUE (NULLS DISTINCT)? LPAREN columns+=colId (COMMA columns+=colId)* unsupportedWithoutOverlaps? RPAREN   # uniqueTableConstraint
  | PRIMARY KEY LPAREN columns+=colId (COMMA columns+=colId)* unsupportedWithoutOverlaps? RPAREN                # primaryKeyTableConstraint
  | FOREIGN KEY LPAREN columns+=colId (COMMA columns+=colId)* RPAREN REFERENCES references              # foreignKeyTableConstraint
  | CHECK LPAREN aExpr RPAREN                                                                           # checkTableConstraint
  | unsupportedTableConstraint skipRest                                                                 # otherTableConstraint
  ;

unsupportedTableConstraint
  : EXCLUDE | NOT NULL | UNIQUE NULLS NOT | UNIQUE USING | PRIMARY KEY USING
  ;

unsupportedWithoutOverlaps
  : WITHOUT OVERLAPS
  ;

unsupportedConstraintOption
  : INCLUDE | WITH | USING | NOT ~(DEFERRABLE | VALID) | NO | ENFORCED
  ;

// ============================================================================
// ALTER TABLE (AlterTableStmt of gram.y), fork issue #230: adding a column or a constraint, a default and NOT NULL
// ============================================================================

alterTableStmt
  : ALTER TABLE unsupportedAlterTarget skipRest
  // a rename of a column, or of the table, is a statement of its own
  | ALTER TABLE (IF EXISTS)? ONLY? table=qualifiedName RENAME CONSTRAINT from=colId TO to=colId
  | ALTER TABLE (IF EXISTS)? ONLY? table=qualifiedName RENAME COLUMN? from=colId TO to=colId
  | ALTER TABLE (IF EXISTS)? ONLY? table=qualifiedName RENAME TO newName=colId
  | ALTER TABLE (IF EXISTS)? ONLY? table=qualifiedName actions+=alterTableAction (COMMA actions+=alterTableAction)*
  ;

// a statement of its own (AlterOwnerStmt of gram.y, and AT_ChangeOwner alone), fork issue #828
alterOwnerStmt
  : ALTER (kind=TABLE (IF EXISTS)? ONLY? | kind=(VIEW | SEQUENCE) (IF EXISTS)? | kind=TYPE) name=qualifiedName OWNER TO owner=roleSpec
  ;

roleSpec
  : colId | CURRENT_ROLE | CURRENT_USER | SESSION_USER
  ;

// ALTER INDEX and ALTER VIEW of a name (RenameStmt of gram.y)
alterRenameStmt
  : ALTER kind=(INDEX | VIEW) (IF EXISTS)? name=qualifiedName RENAME TO newName=colId
  ;

// every table of a tablespace
unsupportedAlterTarget
  : ALL
  ;

alterTableAction
  : ALTER CONSTRAINT constraint=colId constraintAttribute+   # alterConstraintAction
  | ADD COLUMN? (IF NOT EXISTS)? column=colId typename constraints+=columnOption*   # addColumnAction
  | ALTER COLUMN? column=colId (SET DATA)? TYPE typename (COLLATE collation=qualifiedName)? (USING using=aExpr)?  # setColumnTypeAction
  | ADD tableConstraint                                                             # addConstraintAction
  | DROP COLUMN? (IF EXISTS)? column=colId behavior=(CASCADE | RESTRICT)?           # dropColumnAction
  | DROP CONSTRAINT (IF EXISTS)? constraint=colId behavior=(CASCADE | RESTRICT)?    # dropConstraintAction
  | ALTER COLUMN? column=colId SET DEFAULT bExpr                                    # setColumnDefaultAction
  | ALTER COLUMN? column=colId DROP DEFAULT                                         # dropColumnDefaultAction
  | ALTER COLUMN? column=colId SET NOT NULL                                         # setColumnNotNullAction
  | ALTER COLUMN? column=colId DROP NOT NULL                                        # dropColumnNotNullAction
  // as pg_dump writes an identity column (fork issue #848)
  | ALTER COLUMN? column=colId ADD GENERATED generatedWhen AS IDENTITY (LPAREN identityOptions+=identityOption+ RPAREN)?  # addIdentityAction
  | VALIDATE CONSTRAINT constraint=colId                                            # validateConstraintAction
  | ALTER COLUMN? column=colId DROP EXPRESSION (IF EXISTS)?                         # dropExpressionAction
  // what changes no answer in PostgreSQL, and nothing here (fork issue #966)
  | SET reloptions                                                                  # setStorageAction
  | RESET reloptions                                                                # resetStorageAction
  | ALTER COLUMN? column=colId SET STATISTICS (DEFAULT | MINUS? ICONST)             # setStatisticsAction
  | unsupportedAlterAction skipRest                                                 # otherAlterAction
  ;

unsupportedAlterAction
  : SET | RESET | OWNER | VALIDATE | ENABLE | DISABLE | ATTACH | DETACH | INHERIT
  | NO | CLUSTER | REPLICA
  | FORCE | OF | NOT OF
  | ALTER CONSTRAINT
  | ALTER COLUMN? colId (SET ~(NOT | DEFAULT | DATA) | RESET | ADD | DROP (IDENTITY | EXPRESSION) | RESTART | OPTIONS)
  ;

// ============================================================================
// DROP TABLE and DROP INDEX (DropStmt of gram.y), fork issue #230
// ============================================================================

dropStmt
  : DROP INDEX unsupportedDropConcurrently skipRest
  | DROP kind=(TABLE | INDEX | VIEW | TYPE | SEQUENCE) (IF EXISTS)? names+=qualifiedName (COMMA names+=qualifiedName)* behavior=(CASCADE | RESTRICT)?
  ;

unsupportedDropConcurrently
  : CONCURRENTLY
  ;

// ============================================================================
// CREATE INDEX (IndexStmt of gram.y), fork issue #125, over plain columns; CONCURRENTLY, ASC or DESC, and a WHERE condition
// build the same index of the engine (fork issue #380)
// ============================================================================

createIndexStmt
  : CREATE UNIQUE? INDEX CONCURRENTLY? (IF NOT EXISTS name=colId | name=colId)? ON relationExpr (USING method=colId)?
    LPAREN elements+=indexElement (COMMA elements+=indexElement)* RPAREN
    (INCLUDE LPAREN included+=colId (COMMA included+=colId)* RPAREN)?
    (WITH reloptions)?
    (unsupportedIndexOption skipRest)?
    (WHERE predicate=aExpr)?
  ;

indexElement
  : unsupportedIndexExpression skipRest                                                                 # expressionElement
  | column=colId (COLLATE collation=qualifiedName)? operatorClass=colId? order=(ASC | DESC)?
    (unsupportedIndexElementOption skipRest)?                                                           # columnIndexElement
  ;

// an expression in parentheses, or a function call
unsupportedIndexExpression
  : LPAREN
  | colId LPAREN
  ;

unsupportedIndexElementOption
  : NULLS | DOT | LPAREN
  ;

// reloptions of gram.y: WITH of CREATE TABLE and CREATE INDEX, SET and RESET of ALTER TABLE (fork issue #966)
reloptions
  : LPAREN options+=reloption (COMMA options+=reloption)* RPAREN
  ;

reloption
  : name=colLabel (DOT option=colLabel)? (EQ reloptionValue)?
  ;

reloptionValue
  : (PLUS | MINUS)? (ICONST | FCONST)   # numberOption
  | sconst                              # stringOption
  | colLabel                            # wordOption
  ;

unsupportedIndexOption
  : NULLS | TABLESPACE
  ;

// ============================================================================
// CREATE EXTENSION (CreateExtensionStmt of gram.y), fork issue #231: what is built in needs no statement, so the ones that a
// schema usually starts with run and change nothing. The tree builder refuses every other name
// ============================================================================

// ============================================================================
// CREATE VIEW (ViewStmt of gram.y), fork issue #491: a plain view, a stored query that reads like a table
// ============================================================================

createViewStmt
  : CREATE (OR REPLACE)? (unsupportedViewKind skipRest)? VIEW name=qualifiedName columns=cteColumnList?
    (unsupportedViewOption skipRest)? AS body=selectStmt (unsupportedViewCheckOption skipRest)?
  ;

unsupportedViewKind
  : TEMP | TEMPORARY
  ;

unsupportedViewOption
  : WITH
  ;

unsupportedViewCheckOption
  : WITH
  ;

// ============================================================================
// CREATE SEQUENCE and ALTER SEQUENCE (CreateSeqStmt and AlterSeqStmt of gram.y), fork issue #477
// ============================================================================

createSequenceStmt
  : CREATE (unsupportedSequenceKind skipRest)? SEQUENCE (IF NOT EXISTS)? name=qualifiedName options+=sequenceOption*
  ;

alterSequenceStmt
  : ALTER SEQUENCE (IF EXISTS)? name=qualifiedName (RENAME TO newName=colId | OWNED BY owner=qualifiedName | options+=sequenceOption+)
  ;

unsupportedSequenceKind
  : TEMP | TEMPORARY | UNLOGGED
  ;

sequenceOption
  : AS seqType=simpleTypename                       # seqAsOption
  | START WITH? signedInteger                       # seqStartOption
  | INCREMENT BY? signedInteger                     # seqIncrementOption
  | MINVALUE signedInteger                          # seqMinOption
  | MAXVALUE signedInteger                          # seqMaxOption
  | CACHE signedInteger                             # seqCacheOption
  | NO (MINVALUE | MAXVALUE | CYCLE)                # seqNoOption
  | CYCLE                                           # seqCycleOption
  | RESTART (WITH? signedInteger)?                  # seqRestartOption
  | unsupportedSequenceOption skipRest              # seqOtherOption
  ;

unsupportedSequenceOption
  : OWNED | LOGGED | UNLOGGED | SEQUENCE | OWNER | SET
  ;

// ============================================================================
// CREATE TYPE ... AS ENUM and ALTER TYPE ... ADD VALUE, RENAME VALUE (CreateEnumStmt and AlterEnumStmt of gram.y), fork issue #492
// ============================================================================

createTypeStmt
  : CREATE TYPE name=qualifiedName AS ENUM LPAREN (labels+=sconst (COMMA labels+=sconst)*)? RPAREN
  ;

alterTypeStmt
  : ALTER TYPE name=qualifiedName ADD VALUE (IF NOT EXISTS)? label=sconst ((BEFORE | AFTER) neighbor=sconst)?
  | ALTER TYPE name=qualifiedName RENAME VALUE from=sconst TO to=sconst
  ;

createExtensionStmt
  : CREATE EXTENSION (IF NOT EXISTS)? name=colId WITH? (SCHEMA schema=colId)? (unsupportedExtensionOption skipRest)?
  ;

unsupportedExtensionOption
  : VERSION | FROM | CASCADE
  ;

// ============================================================================
// WRITES: INSERT, UPDATE and DELETE (InsertStmt, UpdateStmt and DeleteStmt of gram.y) and the transaction statements
// ============================================================================

insertStmt
  : withClause? INSERT INTO target=insertTarget rest=insertRest onConflict=onConflictClause? returningClause?
  ;

insertTarget
  : qualifiedName (AS alias=colId)?
  ;

insertRest
  : DEFAULT VALUES                                    # insertDefaultValues
  | columns=insertColumnList? (OVERRIDING overriding=(SYSTEM | USER) VALUE)? source=insertSource  # insertColumnsAndSource
  ;

insertColumnList
  : LPAREN items+=insertColumn (COMMA items+=insertColumn)* RPAREN
  ;

insertColumn
  : colId unsupportedIndirection?
  ;

// any query (fork issue #719), a bare VALUES list included: the tree builder tells it apart, because DEFAULT is allowed in it
insertSource
  : selectStmt                         # insertFromQuery
  ;

// ON CONFLICT of PostgreSQL. The target items are read as expressions: an item that is not a plain column name (an expression, an
// index predicate, ON CONSTRAINT) is refused by the tree builder with 0A000
onConflictClause
  : ON CONFLICT target=conflictTarget? DO action=conflictAction
  ;

conflictTarget
  : LPAREN items+=aExpr (COMMA items+=aExpr)* RPAREN (WHERE predicate=aExpr)?   # conflictColumns
  | ON CONSTRAINT name=colId                                                    # conflictConstraint
  ;

conflictAction
  : NOTHING                                                                           # conflictNothing
  | UPDATE SET items+=setClause (COMMA items+=setClause)* (WHERE condition=aExpr)?    # conflictUpdate
  ;

valuesRow
  : LPAREN items+=writeValue (COMMA items+=writeValue)* RPAREN
  ;

// the right side of an assignment and a value of a VALUES row: an expression, or DEFAULT
writeValue
  : DEFAULT              # defaultValue
  | aExpr                # expressionValue
  | unsupportedStarArg   # wholeRowValue
  ;

returningClause
  : RETURNING targetList
  ;

updateStmt
  : withClause? UPDATE target=updateTarget SET items+=setClause (COMMA items+=setClause)*
    (FROM fromItems+=tableRef (COMMA fromItems+=tableRef)*)? writeWhereClause? returningClause?
  ;

updateTarget
  : relationExpr (AS? alias=colId)?
  ;

setClause
  // j['k'] = v sets a member of a jsonb column (fork issue #852)
  : column=colId subscripts+=subscript* unsupportedIndirection? EQ value=writeValue   # setSingle
  // (a, b) = (v1, v2) and (a, b) = ROW(v1, v2): one assignment for each column (fork issue #487); the subquery form is refused below
  | LPAREN columns+=colId (COMMA columns+=colId)* RPAREN EQ ROW? LPAREN values+=writeValue (COMMA values+=writeValue)* RPAREN   # setRow
  | unsupportedMultiAssign skipRest                            # setMultiple
  ;

unsupportedMultiAssign
  : LPAREN
  ;

deleteStmt
  : withClause? DELETE FROM target=updateTarget (USING usingItems+=tableRef (COMMA usingItems+=tableRef)*)? writeWhereClause? returningClause?
  ;

// MERGE of PostgreSQL 18 (MergeStmt of gram.y), fork issue #391. RETURNING is read and refused by the tree builder
mergeStmt
  : withClause? MERGE INTO target=updateTarget USING source=tableRef ON condition=aExpr whens+=mergeWhen+ returningClause?
  ;

mergeWhen
  : WHEN MATCHED (AND condition=aExpr)? THEN action=mergeMatchedAction                          # whenMatched
  | WHEN NOT MATCHED BY SOURCE (AND condition=aExpr)? THEN action=mergeMatchedAction            # whenNotMatchedBySource
  | WHEN NOT MATCHED (BY TARGET)? (AND condition=aExpr)? THEN action=mergeInsertAction          # whenNotMatchedByTarget
  ;

mergeMatchedAction
  : UPDATE SET items+=setClause (COMMA items+=setClause)*   # mergeUpdate
  | DELETE                                                  # mergeDelete
  | DO NOTHING                                              # mergeMatchedNothing
  ;

mergeInsertAction
  : INSERT columns=insertColumnList? VALUES row=valuesRow   # mergeInsertValues
  | INSERT DEFAULT VALUES                                   # mergeInsertDefault
  | DO NOTHING                                              # mergeInsertNothing
  ;

writeWhereClause
  : WHERE aExpr
  | WHERE unsupportedCurrentOf
  ;

unsupportedCurrentOf
  : CURRENT OF colId
  ;

transactionStmt
  : BEGIN transactionKeyword? transactionModes?                                        # beginTransaction
  | START TRANSACTION transactionModes?                                                # startTransaction
  | (COMMIT | END) transactionKeyword? (unsupportedTransactionChain skipRest)?          # commitTransaction
  | (ROLLBACK | ABORT) transactionKeyword? (unsupportedTransactionChain skipRest)?      # rollbackTransaction
  | SAVEPOINT savepoint=colId                                                          # setSavepoint
  | RELEASE SAVEPOINT? savepoint=colId                                                 # releaseSavepoint
  | ROLLBACK transactionKeyword? TO SAVEPOINT? savepoint=colId                         # rollbackToSavepoint
  ;

transactionKeyword
  : WORK
  | TRANSACTION
  ;

transactionModes
  : transactionMode (COMMA? transactionMode)*
  ;

// DEFERRABLE says nothing without SERIALIZABLE, as in PostgreSQL
transactionMode
  : ISOLATION LEVEL (READ (COMMITTED | UNCOMMITTED) | REPEATABLE READ)   # isolationMode
  | READ (ONLY | WRITE)                                                  # accessMode
  | NOT? DEFERRABLE                                                      # deferrableMode
  | unsupportedTransactionMode skipRest                                  # otherMode
  ;

unsupportedTransactionMode
  : ISOLATION LEVEL SERIALIZABLE
  ;

unsupportedTransactionChain
  : AND
  ;

// two-phase commit: the other statements that start with COMMIT or ROLLBACK
unsupportedTransactionStmt
  : (COMMIT | ROLLBACK) PREPARED
  ;

// ============================================================================
// SELECT (select_no_parens and simple_select of gram.y)
// ============================================================================

selectStmt
  : withClause? queryExpr sortClause? (lockingClause+ selectLimit? | selectLimit lockingClause*)?
  ;

// WITH RECURSIVE (fork issue #498): a query of the form non_recursive_term UNION [ALL] recursive_term may read its own name
withClause
  : WITH RECURSIVE? items+=commonTableExpr (COMMA items+=commonTableExpr)*
  ;

commonTableExpr
  : name=colId columns=cteColumnList? AS cteMaterialized? LPAREN body=selectStmt RPAREN (unsupportedCteClause skipRest)?
  // a data-modifying statement (fork issue #381): the planner runs it once, and its RETURNING rows are the rows of the name
  | name=colId columns=cteColumnList? AS cteMaterialized? LPAREN write=writeStmt RPAREN
  | name=colId columns=cteColumnList? AS cteMaterialized? LPAREN unsupportedCteBody skipRest
  ;

cteColumnList
  : LPAREN names+=colId (COMMA names+=colId)* RPAREN
  ;

// AS MATERIALIZED and AS NOT MATERIALIZED only steer the plan of PostgreSQL: the rows are the same
cteMaterialized
  : MATERIALIZED
  | NOT MATERIALIZED
  ;

unsupportedCteBody
  : MERGE
  ;

unsupportedCteClause
  : SEARCH | CYCLE
  ;

// select_clause of gram.y: INTERSECT binds tighter than UNION and EXCEPT, which group to the left
queryExpr
  : l=queryExpr INTERSECT setQuantifier? r=queryExpr                 # intersectQuery
  | l=queryExpr op=(UNION | EXCEPT) setQuantifier? r=queryExpr       # unionQuery
  | queryPrimary                                                     # primaryQuery
  ;

setQuantifier
  : ALL
  | DISTINCT
  ;

queryPrimary
  : simpleSelect                         # simpleQuery
  | LPAREN selectStmt RPAREN             # parenQuery
  | valuesQuery                          # valuesQueryPrimary
  | unsupportedQueryForm skipRest        # unsupportedQuery
  ;

// VALUES as a query (values_clause of gram.y): the rows of constants and expressions that a FROM item, an IN list, a WITH query or a
// statement of its own reads. The source of an INSERT is this rule too, where a bare list may hold DEFAULT
valuesQuery
  : VALUES rows+=valuesQueryRow (COMMA rows+=valuesQueryRow)*
  ;

// the items are writeValue so that DEFAULT parses and is refused with PostgreSQL's own error (42601), not as a subquery in FROM
valuesQueryRow
  : LPAREN items+=writeValue (COMMA items+=writeValue)* RPAREN
  ;

unsupportedQueryForm
  : TABLE
  ;

simpleSelect
  : SELECT selectQuantifier? targetList? intoClause? fromClause? whereClause? groupClause? havingClause?
    windowClause?
  ;

selectQuantifier
  : ALL
  // DISTINCT ON (a, b): the first row of each value of the keys, in the order of ORDER BY (fork issue #244)
  | DISTINCT (ON LPAREN distinctOn+=aExpr (COMMA distinctOn+=aExpr)* RPAREN)?
  ;

// SELECT ... INTO name (fork issue #486): the same as CREATE TABLE name AS SELECT ..., at the top of a statement only
intoClause
  : INTO (unsupportedIntoKind skipRest)? TABLE? into=qualifiedName
  ;

unsupportedIntoKind
  : TEMP | TEMPORARY | UNLOGGED
  ;

// WINDOW name AS (spec), ...: a window may start from an earlier one (fork issue #483)
windowClause
  : WINDOW defs+=windowDefinition (COMMA defs+=windowDefinition)*
  ;

windowDefinition
  : name=colId AS windowSpec
  ;

// The locking clauses (fork issue #854)
lockingClause
  : FOR lockStrength (OF tables+=qualifiedName (COMMA tables+=qualifiedName)*)? (NOWAIT | SKIP_KW LOCKED)?
  | FOR unsupportedLockingClause skipRest
  ;

lockStrength
  : UPDATE | NO KEY UPDATE | SHARE | KEY SHARE
  ;

unsupportedLockingClause
  : READ
  ;

// ---------------------------------------------------------------- select list

targetList
  : items+=targetEl (COMMA items+=targetEl)*
  ;

targetEl
  : STAR                                 # targetStar
  | qualifiedStar                        # targetQualifiedStar
  | aExpr (AS colLabel | bareColLabel)?  # targetExpression
  ;

qualifiedStar
  : first=colId (DOT rest+=colLabel)* DOT STAR
  ;

// ---------------------------------------------------------------- FROM

fromClause
  : FROM items+=tableRef (COMMA items+=tableRef)*
  ;

// The order of the join alternatives is their precedence, and a rule that does not end in tableRef is a suffix whose right operand
// takes everything it can: crossJoinRef is first so that a CROSS JOIN (which has no qualifier to end it) takes only its own
// right operand and the joins group to the left, as in PostgreSQL: a CROSS JOIN b JOIN c ON x is (a CROSS JOIN b) JOIN c ON x.
tableRef
  : relationExpr aliasClause? unsupportedTablesample?     # tableNameRef
  | tableRef CROSS JOIN tableRef                          # crossJoinRef
  | tableRef joinKind? JOIN tableRef joinQual             # joinRef
  | tableRef naturalJoinKind JOIN tableRef                 # naturalJoinRef
  | LATERAL? LPAREN selectStmt RPAREN derivedAlias?       # derivedRef
  | LPAREN tableRef RPAREN                                # parenRef
  | LPAREN tableRef RPAREN unsupportedJoinAlias           # unsupportedParenAliasRef
  | unsupportedTableRef unsupportedTableAlias?            # unsupportedRef
  // a function in FROM (func_table of gram.y), fork issue #243: it may read the tables before it, with or without LATERAL
  | LATERAL? funcApplication (WITH ORDINALITY)? functionAlias?   # functionRef
  ;

functionAlias
  : derivedAlias
  | unsupportedColumnDefinitions
  ;

// AS t(a int, b text): the column definitions of a function that returns records
unsupportedColumnDefinitions
  : AS? colId? LPAREN colId typename (COMMA colId typename)* RPAREN
  ;

joinKind
  : INNER
  | LEFT OUTER?
  | RIGHT OUTER?
  | FULL OUTER?
  ;

joinQual
  : ON aExpr
  | USING LPAREN names+=colId (COMMA names+=colId)* RPAREN (unsupportedJoinUsingAlias)?
  ;

unsupportedJoinUsingAlias
  : AS colId
  ;

// NATURAL JOIN: USING over the columns that both sides have, fork issue #498
naturalJoinKind
  : NATURAL (INNER | LEFT OUTER? | RIGHT OUTER? | FULL OUTER?)?
  ;

unsupportedJoinAlias
  : AS? colId unsupportedColumnAliases?
  ;

unsupportedTablesample
  : TABLESAMPLE funcName parenGroup (REPEATABLE parenGroup)?
  ;

unsupportedTableRef
  : LATERAL parenGroup
  | LATERAL? ROWS FROM parenGroup
  | LATERAL? XMLTABLE parenGroup
  | LATERAL? JSON_TABLE parenGroup
  // these keywords are functions in FROM too, and may carry column definitions: AS (a int, b int)
  | (COALESCE | GREATEST | LEAST | NULLIF) parenGroup (AS parenGroup)?
  | subqueryGroup
  ;

relationExpr
  : qualifiedName STAR?
  | ONLY qualifiedName
  | ONLY LPAREN qualifiedName RPAREN
  ;

qualifiedName
  : first=colId (DOT rest+=attrName)*
  ;

attrName
  : colLabel
  ;

// the alias of a subquery in FROM, with the list of its column names
derivedAlias
  : AS? alias=colId columns=cteColumnList?
  ;

aliasClause
  : AS alias=colId unsupportedColumnAliases?
  | alias=colId unsupportedColumnAliases?
  ;

unsupportedColumnAliases
  : parenGroup
  ;

unsupportedTableAlias
  : AS? colId unsupportedColumnAliases?
  ;

// ---------------------------------------------------------------- WHERE, GROUP BY, HAVING

whereClause
  : WHERE aExpr
  ;

groupClause
  : GROUP BY unsupportedGroupByQuantifier? items+=groupByItem (COMMA items+=groupByItem)*
  ;

// ROLLUP, CUBE, GROUPING SETS and () (fork issue #485): a composite element (a, b) is read as a row by aExpr and unpacked by the builder
groupByItem
  : ROLLUP LPAREN elements+=aExpr (COMMA elements+=aExpr)* RPAREN                          # rollupGroupItem
  | CUBE LPAREN elements+=aExpr (COMMA elements+=aExpr)* RPAREN                            # cubeGroupItem
  | GROUPING SETS LPAREN sets+=groupByItem (COMMA sets+=groupByItem)* RPAREN                # groupingSetsGroupItem
  | LPAREN RPAREN                                                                          # emptyGroupItem
  | aExpr                                                                                  # plainGroupItem
  ;


unsupportedGroupByQuantifier
  : ALL
  | DISTINCT
  ;

havingClause
  : HAVING aExpr
  ;

// ---------------------------------------------------------------- ORDER BY, LIMIT, OFFSET

sortClause
  : ORDER BY items+=sortBy (COMMA items+=sortBy)*
  ;

sortBy
  : aExpr unsupportedSortUsing                 # sortUsing
  | aExpr dir=(ASC | DESC)? nullsOrder?        # sortKey
  ;

unsupportedSortUsing
  : USING (LT | GT | EQ | LE | GE | NE | OP | TILDE | PLUS | MINUS | STAR | SLASH | PERCENT | CARET)
  ;

nullsOrder
  : NULLS (FIRST | LAST)
  ;

selectLimit
  : limitClause offsetClause?
  | offsetClause limitClause?
  ;

limitClause
  : LIMIT (aExpr | ALL) unsupportedLimitComma?
  // FETCH FIRST n ROWS ONLY is LIMIT n
  | FETCH (FIRST | NEXT) fetchFirstValue? (ROW | ROWS) (ONLY | unsupportedWithTies)
  ;

unsupportedLimitComma
  : COMMA aExpr
  ;

unsupportedWithTies
  : WITH TIES
  ;

offsetClause
  : OFFSET aExpr
  | OFFSET fetchFirstValue (ROW | ROWS)
  ;

fetchFirstValue
  : cExpr
  | PLUS (ICONST | FCONST)
  | MINUS (ICONST | FCONST)
  ;

// ============================================================================
// EXPRESSIONS (a_expr, b_expr and c_expr of gram.y)
// ============================================================================

// Alternatives from the tightest operator to the loosest: the precedence table of PostgreSQL.
aExpr
  : cExpr                                                                     # primaryExpr
  | aExpr TYPECAST typename                                                   # typecastExpr
  | op=(PLUS | MINUS) aExpr                                                   # unaryExpr
  | aExpr COLLATE qualifiedName                                               # collateExpr
  | aExpr unsupportedAtTimeZone                                               # unsupportedAtTimeZoneExpr
  | l=aExpr AT TIME ZONE r=aExpr                                               # atTimeZoneExpr
  | l=aExpr CARET r=aExpr                                                     # powerExpr
  | l=aExpr op=(STAR | SLASH | PERCENT) r=aExpr                               # multiplicativeExpr
  | l=aExpr op=(PLUS | MINUS) r=aExpr                                         # additiveExpr
  | TILDE aExpr                                                               # bitNotExpr
  | unsupportedPrefixOperator aExpr                                           # unsupportedPrefixExpr
  | l=aExpr opr=operatorName r=aExpr                                          # operatorExpr
  | l=aExpr OPERATOR LPAREN (colId DOT)? op=(LT | GT | EQ | LE | GE | NE) RPAREN
      quantifier=(ANY | SOME | ALL) LPAREN selectStmt RPAREN                    # schemaQuantifiedSubqueryExpr
  | l=aExpr OPERATOR LPAREN (colId DOT)? op=(LT | GT | EQ | LE | GE | NE) RPAREN
      quantifier=(ANY | SOME | ALL) LPAREN r=aExpr RPAREN                       # schemaQuantifiedArrayExpr
  | aExpr NOT? IN LPAREN selectStmt RPAREN                                    # inSubqueryExpr
  | aExpr NOT? IN LPAREN exprList RPAREN                                      # inListExpr
  | aExpr NOT? IN unsupportedInSubquery                                       # unsupportedInExpr
  | aExpr NOT? BETWEEN ASYMMETRIC? low=bExpr AND high=aExpr                   # betweenExpr
  | aExpr NOT? BETWEEN unsupportedSymmetric low=bExpr AND high=aExpr          # unsupportedBetweenExpr
  | aExpr NOT? op=(LIKE | ILIKE) quant=(ANY | ALL | SOME) LPAREN pattern=aExpr RPAREN   # likeQuantifiedExpr
  | aExpr NOT? op=(LIKE | ILIKE) pattern=bExpr ESCAPE escape=aExpr           # likeEscapeExpr
  | aExpr NOT? op=(LIKE | ILIKE) pattern=aExpr                                # likeExpr
  | aExpr NOT? SIMILAR TO pattern=bExpr ESCAPE escape=aExpr                   # similarEscapeExpr
  | aExpr NOT? SIMILAR TO pattern=aExpr                                       # similarExpr
  | l=aExpr op=(LT | GT | EQ | LE | GE | NE) quantifier=(ANY | SOME | ALL) LPAREN selectStmt RPAREN   # quantifiedSubqueryExpr
  | l=aExpr op=(LT | GT | EQ | LE | GE | NE) quantifier=(ANY | SOME | ALL) LPAREN r=aExpr RPAREN      # quantifiedArrayExpr
  | l=aExpr opr=operatorName quantifier=(ANY | SOME | ALL) LPAREN r=aExpr RPAREN                        # operatorQuantifiedExpr
  | aExpr unsupportedQuantifiedComparison                                     # unsupportedQuantifiedExpr
  | l=aExpr OVERLAPS r=aExpr                                                  # overlapsExpr
  | l=aExpr op=(LT | GT | EQ | LE | GE | NE) r=aExpr                          # comparisonExpr
  | aExpr IS NOT? NULL                                                        # isNullExpr
  | aExpr op=(ISNULL | NOTNULL)                                               # isNullPostfixExpr
  | l=aExpr IS NOT? DISTINCT FROM r=aExpr                                     # isDistinctExpr
  | aExpr IS NOT? truth=(TRUE | FALSE | UNKNOWN)                              # booleanTestExpr
  | aExpr unsupportedIsForm                                                   # unsupportedIsExpr
  | NOT aExpr                                                                 # notExpr
  | l=aExpr AND r=aExpr                                                       # andExpr
  | l=aExpr OR r=aExpr                                                        # orExpr
  ;

// b_expr: the operands of BETWEEN and POSITION, without the boolean and pattern operators
bExpr
  : cExpr                                                                     # bPrimaryExpr
  | bExpr TYPECAST typename                                                   # bTypecastExpr
  | op=(PLUS | MINUS) bExpr                                                   # bUnaryExpr
  | l=bExpr CARET r=bExpr                                                     # bPowerExpr
  | l=bExpr op=(STAR | SLASH | PERCENT) r=bExpr                               # bMultiplicativeExpr
  | l=bExpr op=(PLUS | MINUS) r=bExpr                                         # bAdditiveExpr
  | TILDE bExpr                                                               # bBitNotExpr
  | unsupportedPrefixOperator bExpr                                           # bUnsupportedPrefixExpr
  | l=bExpr opr=operatorName r=bExpr                                          # bOperatorExpr
  | l=bExpr op=(LT | GT | EQ | LE | GE | NE) r=bExpr                          # bComparisonExpr
  ;

// An operator, as it is or with its schema, as psql and pg_dump write the matching of names: OPERATOR(pg_catalog.~)
operatorName
  : OP
  | TILDE
  | OPERATOR LPAREN (colId DOT)? qualifiedOperator RPAREN
  ;

qualifiedOperator
  : OP | TILDE | EQ | NE | LT | GT | LE | GE | PLUS | MINUS | STAR | SLASH | PERCENT | CARET
  ;

unsupportedPrefixOperator
  : OP
  ;

unsupportedInSubquery
  : subqueryGroup
  ;

unsupportedSymmetric
  : SYMMETRIC
  ;

unsupportedQuantifiedComparison
  : (PLUS | MINUS | STAR | SLASH | PERCENT | CARET | OP | TILDE) (ANY | SOME | ALL) parenGroup
  ;

unsupportedIsForm
  : IS NOT? (DOCUMENT | NORMALIZED | NFC | NFD | NFKC | NFKD | OF parenGroup | JSON)
  ;

cExpr
  : columnRef                                                                  # columnRefExpr
  | aexprConst                                                                 # constExpr
  | PARAM                                                                      # paramExpr
  | LPAREN selectStmt RPAREN                                                   # scalarSubqueryExpr
  | LPAREN aExpr RPAREN                                                        # parenExpr
  | LPAREN aExpr RPAREN subscripts+=subscript+                                 # parenSubscriptExpr
  | LPAREN aExpr RPAREN unsupportedIndirection                                 # unsupportedParenIndirectionExpr
  | LPAREN unsupportedStarArg RPAREN                                           # unsupportedParenStarExpr
  // (a, b): read in a comparison of two rows and in IN with a list of rows; refused everywhere else by the tree builder
  | LPAREN items+=aExpr (COMMA items+=aExpr)+ RPAREN                          # implicitRowExpr
  | LPAREN aExpr unsupportedRowComma RPAREN                                   # unsupportedRowExpr
  | GROUPING LPAREN exprList RPAREN                                              # groupingCallExpr
  | caseExpr                                                                   # caseExprAlt
  | CAST LPAREN aExpr AS typename RPAREN                                       # castExpr
  | funcApplication filterClause? overClause                                   # windowCallExpr
  | funcApplication withinGroupClause filterClause?                             # withinGroupCallExpr
  | funcApplication filterClause? unsupportedFunctionSuffix?                   # functionCallExpr
  | fn=(COALESCE | GREATEST | LEAST) LPAREN exprList RPAREN                    # variadicSpecialExpr
  | NULLIF LPAREN l=aExpr COMMA r=aExpr RPAREN                                 # nullIfExpr
  | CURRENT_DATE                                                               # currentDateExpr
  | CURRENT_SCHEMA                                                             # currentSchemaExpr
  | fn=(CURRENT_USER | SESSION_USER | USER | CURRENT_ROLE | CURRENT_CATALOG)   # sessionFunctionExpr
  | fn=(CURRENT_TIME | CURRENT_TIMESTAMP | LOCALTIME | LOCALTIMESTAMP) (LPAREN ICONST RPAREN)?   # timeFunctionExpr
  | EXTRACT LPAREN extractArg FROM aExpr RPAREN                                # extractExpr
  | POSITION LPAREN l=bExpr IN r=bExpr RPAREN                                  # positionExpr
  | SUBSTRING LPAREN substrList RPAREN                                         # substringFromExpr
  | OVERLAY LPAREN s=aExpr PLACING r=aExpr FROM n=aExpr (FOR m=aExpr)? RPAREN    # overlayExpr
  | SUBSTRING LPAREN funcArgList? RPAREN                                       # substringCallExpr
  | TRIM LPAREN kind=(BOTH | LEADING | TRAILING)? trimList RPAREN              # trimExpr
  | EXISTS LPAREN selectStmt RPAREN                                            # existsExpr
  | ARRAY LBRACKET exprList? RBRACKET                                          # arrayExpr
  | ARRAY LPAREN selectStmt RPAREN                                             # arraySubqueryExpr
  | unsupportedPrimary                                                         # unsupportedPrimaryExpr
  ;

unsupportedIndirection
  : DOT (colLabel | STAR)
  | bracketGroup
  ;

unsupportedRowComma
  : COMMA balancedTokens
  ;

// FILTER (WHERE condition) of an aggregate (filter_clause of gram.y), fork issue #234
// the ordered-set aggregates: percentile_cont, percentile_disc and mode (fork issue #484)
withinGroupClause
  : WITHIN GROUP LPAREN sortClause RPAREN
  ;

filterClause
  : FILTER LPAREN WHERE aExpr RPAREN
  ;

// OVER (window_specification) or OVER name, with a frame of ROWS, RANGE or GROUPS and its EXCLUDE (fork issue #483)
overClause
  : OVER windowSpec
  | OVER named=colId
  ;

windowSpec
  : LPAREN (PARTITION BY partition+=aExpr (COMMA partition+=aExpr)*)? sortClause? frameClause? RPAREN
  | LPAREN existing=colId (PARTITION BY partition+=aExpr (COMMA partition+=aExpr)*)? sortClause? frameClause? RPAREN
  ;

frameClause
  : frameKind=(ROWS | RANGE | GROUPS) (startBound=frameBound | BETWEEN startBound=frameBound AND endBound=frameBound)
    (EXCLUDE (CURRENT ROW | GROUP | TIES | NO OTHERS))?
  ;

frameBound
  : UNBOUNDED PRECEDING
  | UNBOUNDED FOLLOWING
  | CURRENT ROW
  | aExpr PRECEDING
  | aExpr FOLLOWING
  ;

unsupportedFunctionSuffix
  : WITHIN GROUP parenGroup
  ;

// a subquery, EXISTS, an array, a row, GROUPING, and the keyword functions the subset does not have
unsupportedPrimary
  : subqueryGroup
  | EXISTS parenGroup
  | ARRAY (bracketGroup | parenGroup)
  | ROW parenGroup
  | SYSTEM_USER
  | COLLATION FOR parenGroup
  | (OVERLAY | NORMALIZE | TREAT | XMLCONCAT | XMLELEMENT | XMLEXISTS | XMLFOREST | XMLPARSE | XMLPI | XMLROOT | XMLSERIALIZE
    | JSON | JSON_ARRAY | JSON_ARRAYAGG | JSON_EXISTS | JSON_OBJECT | JSON_OBJECTAGG | JSON_QUERY | JSON_SCALAR
    | JSON_SERIALIZE | JSON_VALUE | MERGE_ACTION) parenGroup
  ;

columnRef
  : first=colId (DOT rest+=attrName)* subscripts+=subscript* unsupportedSubscript?
  ;

// a[i]: read as the subscript of a jsonb value (fork issue #289); a slice, and a subscript of an array, are read by unsupportedSubscript
subscript
  : LBRACKET index=aExpr RBRACKET
  | LBRACKET lower=aExpr? COLON upper=aExpr? RBRACKET
  ;

unsupportedSubscript
  : bracketGroup
  ;

caseExpr
  : CASE operand=aExpr? whens+=whenClause+ (ELSE otherwise=aExpr)? END
  ;

whenClause
  : WHEN cond=aExpr THEN res=aExpr
  ;

exprList
  : items+=aExpr (COMMA items+=aExpr)*
  ;

// ---------------------------------------------------------------- function calls

funcApplication
  : name=funcName LPAREN RPAREN                                  # funcNoArgs
  | name=funcName LPAREN STAR RPAREN                             # funcStar
  // the ORDER BY of an aggregate (opt_sort_clause of func_application), fork issue #234
  | name=funcName LPAREN q=(ALL | DISTINCT)? args=funcArgList order=sortClause? RPAREN   # funcWithArgs
  ;

funcName
  : typeFunctionName                    # simpleFuncName
  | head=colId (DOT tail+=colLabel)+    # qualifiedFuncName
  ;

funcArgList
  : items+=funcArgExpr (COMMA items+=funcArgExpr)*
  ;

funcArgExpr
  : namedArg
  | unsupportedVariadic
  | unsupportedStarArg
  | aExpr
  ;

// a named argument is read for make_interval; any other function refuses it (AstBuilder, fork issue #500)
namedArg
  : paramName (COLON_EQUALS | EQUALS_GREATER) aExpr
  ;

paramName
  : typeFunctionName
  ;

unsupportedVariadic
  : VARIADIC aExpr
  ;

extractArg
  : identTok
  | YEAR
  | MONTH
  | DAY
  | HOUR
  | MINUTE
  | SECOND
  | sconst
  ;

substrList
  : a=aExpr FROM b=aExpr FOR c=aExpr     # substrFromFor
  | a=aExpr FOR c=aExpr FROM b=aExpr     # substrForFrom
  | a=aExpr FROM b=aExpr                 # substrFrom
  | a=aExpr FOR c=aExpr                  # substrFor
  | aExpr unsupportedSimilarEscape       # substrSimilar
  ;

unsupportedSimilarEscape
  : SIMILAR aExpr ESCAPE aExpr
  ;

trimList
  : (chars=aExpr FROM | FROM)? src=exprList
  ;

// ---------------------------------------------------------------- constants (AexprConst)

aexprConst
  : ICONST                                  # integerConst
  | FCONST                                  # decimalConst
  | sconst                                  # stringConst
  | unsupportedBitString                    # unsupportedBitConst
  | TRUE                                    # trueConst
  | FALSE                                   # falseConst
  | NULL                                    # nullConst
  | funcName sconst                         # genericTypedConst
  | constTypename sconst                    # typedConst
  | INTERVAL sconst intervalFields?         # intervalConst
  | INTERVAL LPAREN ICONST RPAREN sconst    # intervalPrecisionConst
  ;

sconst
  : SCONST
  | ESTRING
  | DOLLAR_STRING
  | unicodeString
  ;

// U&'d\0061t\+000061' with an optional UESCAPE (fork issue #498)
unicodeString
  : USCONST (UESCAPE SCONST)?
  ;

unsupportedBitString
  : BCONST
  | XCONST
  ;

constTypename
  : numericType
  | characterType
  | datetimeType
  | jsonType
  ;

// the type json of PostgreSQL, a keyword there: the parser reads it and the binding refuses it, as the language has jsonb only
jsonType
  : JSON
  ;

// ============================================================================
// TYPE NAMES (Typename, SimpleTypename and their rules in gram.y)
// ============================================================================

typename
  : simpleTypename arrayBounds?
  | unsupportedSetof
  ;

unsupportedSetof
  : SETOF simpleTypename arrayBounds?
  ;

arrayBounds
  : (LBRACKET ICONST? RBRACKET)+
  | ARRAY (LBRACKET ICONST RBRACKET)?
  ;

simpleTypename
  : genericType          # genericTypeName
  | numericType          # numericTypeName
  | characterType        # characterTypeName
  | datetimeType         # datetimeTypeName
  | intervalType         # intervalTypeName
  | unsupportedBitType   # bitTypeName
  | jsonType             # jsonTypeName
  ;

genericType
  : first=typeFunctionName (DOT rest+=attrName)* typeModifiers?
  ;

typeModifiers
  : LPAREN exprList RPAREN
  ;

numericType
  : INT
  | INTEGER
  | SMALLINT
  | BIGINT
  | REAL
  | BOOLEAN
  | FLOAT (LPAREN ICONST RPAREN)?
  | DOUBLE PRECISION
  | (DECIMAL | DEC | NUMERIC) typeModifiers?
  ;

characterType
  : (CHARACTER | CHAR) VARYING? (LPAREN ICONST RPAREN)?
  | VARCHAR (LPAREN ICONST RPAREN)?
  ;

datetimeType
  : (TIMESTAMP | TIME) (LPAREN ICONST RPAREN)? ((WITH | WITHOUT) TIME ZONE)?
  ;

intervalType
  : INTERVAL intervalFields?
  | INTERVAL LPAREN ICONST RPAREN
  ;

intervalFields
  : YEAR (TO MONTH)?
  | MONTH
  | DAY (TO (HOUR | MINUTE | intervalSecond))?
  | HOUR (TO (MINUTE | intervalSecond))?
  | MINUTE (TO intervalSecond)?
  | intervalSecond
  ;

intervalSecond
  : SECOND (LPAREN ICONST RPAREN)?
  ;

unsupportedBitType
  : BIT VARYING? parenGroup?
  | NATIONAL (CHARACTER | CHAR) VARYING? parenGroup?
  | NCHAR VARYING? parenGroup?
  ;

// ============================================================================
// NAMES AND KEYWORD CLASSES (ColId, type_function_name, ColLabel, BareColLabel of gram.y)
// ============================================================================

identTok
  : IDENT
  | QUOTED_IDENT
  | unsupportedUnicodeIdent
  ;

colId
  : identTok
  | unreservedKeyword
  | colNameKeyword
  ;

typeFunctionName
  : identTok
  | unreservedKeyword
  | typeFuncNameKeyword
  ;

colLabel
  : identTok
  | unreservedKeyword
  | colNameKeyword
  | typeFuncNameKeyword
  | reservedKeyword
  ;

bareColLabel
  : identTok
  | bareLabelKeyword
  ;

unsupportedAtTimeZone
  : AT LOCAL
  ;

unsupportedStarArg
  : colId (DOT colLabel)* DOT STAR
  ;

unsupportedUnicodeIdent
  : UIDENT (UESCAPE SCONST)?
  ;

// Groups of tokens that the grammar does not read but has to be able to skip, so that what follows them is still read.
parenGroup
  : LPAREN balancedTokens RPAREN
  ;

bracketGroup
  : LBRACKET (~(LBRACKET | RBRACKET) | bracketGroup)* RBRACKET
  ;

balancedTokens
  : (~(LPAREN | RPAREN) | parenGroup)*
  ;

subqueryGroup
  : LPAREN (SELECT | WITH | VALUES | TABLE) balancedTokens RPAREN
  | LPAREN subqueryGroup balancedTokens RPAREN
  ;

// the rest of the statement after a construct the grammar does not read
skipRest
  : (~SEMI)*
  ;

unreservedKeyword
  : ABORT | ABSENT | ABSOLUTE | ACCESS | ACTION | ADD
  | ADMIN | AFTER | AGGREGATE | ALSO | ALTER | ALWAYS
  | ASENSITIVE | ASSERTION | ASSIGNMENT | AT | ATOMIC | ATTACH
  | ATTRIBUTE | BACKWARD | BEFORE | BEGIN | BREADTH | BY
  | CACHE | CALL | CALLED | CASCADE | CASCADED | CATALOG
  | CHAIN | CHARACTERISTICS | CHECKPOINT | CLASS | CLOSE | CLUSTER
  | COLUMNS | COMMENT | COMMENTS | COMMIT | COMMITTED | COMPRESSION
  | CONDITIONAL | CONFIGURATION | CONFLICT | CONNECTION | CONSTRAINTS | CONTENT
  | CONTINUE | CONVERSION | COPY | COST | CSV | CUBE
  | CURRENT | CURSOR | CYCLE | DATA | DATABASE | DAY
  | DEALLOCATE | DECLARE | DEFAULTS | DEFERRED | DEFINER | DELETE
  | DELIMITER | DELIMITERS | DEPENDS | DEPTH | DETACH | DICTIONARY
  | DISABLE | DISCARD | DOCUMENT | DOMAIN | DOUBLE | DROP
  | EACH | EMPTY | ENABLE | ENCODING | ENCRYPTED | ENFORCED
  | ENUM | ERROR | ESCAPE | EVENT | EXCLUDE | EXCLUDING
  | EXCLUSIVE | EXECUTE | EXPLAIN | EXPRESSION | EXTENSION | EXTERNAL
  | FAMILY | FILTER | FINALIZE | FIRST | FOLLOWING | FORCE
  | FORMAT | FORWARD | FUNCTION | FUNCTIONS | GENERATED | GLOBAL
  | GRANTED | GROUPS | HANDLER | HEADER | HOLD | HOUR
  | IDENTITY | IF | IMMEDIATE | IMMUTABLE | IMPLICIT | IMPORT
  | INCLUDE | INCLUDING | INCREMENT | INDENT | INDEX | INDEXES
  | INHERIT | INHERITS | INLINE | INPUT | INSENSITIVE | INSERT
  | INSTEAD | INVOKER | ISOLATION | KEEP | KEY | KEYS
  | LABEL | LANGUAGE | LARGE | LAST | LEAKPROOF | LEVEL
  | LISTEN | LOAD | LOCAL | LOCATION | LOCK | LOCKED
  | LOGGED | MAPPING | MATCH | MATCHED | MATERIALIZED | MAXVALUE
  | MERGE | METHOD | MINUTE | MINVALUE | MODE | MONTH
  | MOVE | NAME | NAMES | NESTED | NEW | NEXT
  | NFC | NFD | NFKC | NFKD | NO | NORMALIZED
  | NOTHING | NOTIFY | NOWAIT | NULLS | OBJECT | OBJECTS
  | OF | OFF | OIDS | OLD | OMIT | OPERATOR
  | OPTION | OPTIONS | ORDINALITY | OTHERS | OVER | OVERRIDING
  | OWNED | OWNER | PARALLEL | PARAMETER | PARSER | PARTIAL
  | PARTITION | PASSING | PASSWORD | PATH | PERIOD | PLAN
  | PLANS | POLICY | PRECEDING | PREPARE | PREPARED | PRESERVE
  | PRIOR | PRIVILEGES | PROCEDURAL | PROCEDURE | PROCEDURES | PROGRAM
  | PUBLICATION | QUOTE | QUOTES | RANGE | READ | REASSIGN
  | RECURSIVE | REF | REFERENCING | REFRESH | REINDEX | RELATIVE
  | RELEASE | RENAME | REPEATABLE | REPLACE | REPLICA | RESET
  | RESTART | RESTRICT | RETURN | RETURNS | REVOKE | ROLE
  | ROLLBACK | ROLLUP | ROUTINE | ROUTINES | ROWS | RULE
  | SAVEPOINT | SCALAR | SCHEMA | SCHEMAS | SCROLL | SEARCH
  | SECOND | SECURITY | SEQUENCE | SEQUENCES | SERIALIZABLE | SERVER
  | SESSION | SET | SETS | SHARE | SHOW | SIMPLE
  | SKIP_KW | SNAPSHOT | SOURCE | SQL | STABLE | STANDALONE
  | START | STATEMENT | STATISTICS | STDIN | STDOUT | STORAGE
  | STORED | STRICT | STRING | STRIP | SUBSCRIPTION | SUPPORT
  | SYSID | SYSTEM | TABLES | TABLESPACE | TARGET | TEMP
  | TEMPLATE | TEMPORARY | TEXT | TIES | TRANSACTION | TRANSFORM
  | TRIGGER | TRUNCATE | TRUSTED | TYPE | TYPES | UESCAPE
  | UNBOUNDED | UNCOMMITTED | UNCONDITIONAL | UNENCRYPTED | UNKNOWN | UNLISTEN
  | UNLOGGED | UNTIL | UPDATE | VACUUM | VALID | VALIDATE
  | VALIDATOR | VALUE | VARYING | VERSION | VIEW | VIEWS
  | VIRTUAL | VOLATILE | WHITESPACE | WITHIN | WITHOUT | WORK
  | WRAPPER | WRITE | XML | YEAR | YES | ZONE
  ;

colNameKeyword
  : BETWEEN | BIGINT | BIT | BOOLEAN | CHAR | CHARACTER
  | COALESCE | DEC | DECIMAL | EXISTS | EXTRACT | FLOAT
  | GREATEST | GROUPING | INOUT | INT | INTEGER | INTERVAL
  | JSON | JSON_ARRAY | JSON_ARRAYAGG | JSON_EXISTS | JSON_OBJECT | JSON_OBJECTAGG
  | JSON_QUERY | JSON_SCALAR | JSON_SERIALIZE | JSON_TABLE | JSON_VALUE | LEAST
  | MERGE_ACTION | NATIONAL | NCHAR | NONE | NORMALIZE | NULLIF
  | NUMERIC | OUT | OVERLAY | POSITION | PRECISION | REAL
  | ROW | SETOF | SMALLINT | SUBSTRING | TIME | TIMESTAMP
  | TREAT | TRIM | VALUES | VARCHAR | XMLATTRIBUTES | XMLCONCAT
  | XMLELEMENT | XMLEXISTS | XMLFOREST | XMLNAMESPACES | XMLPARSE | XMLPI
  | XMLROOT | XMLSERIALIZE | XMLTABLE
  ;

typeFuncNameKeyword
  : AUTHORIZATION | BINARY | COLLATION | CONCURRENTLY | CROSS | CURRENT_SCHEMA
  | FREEZE | FULL | ILIKE | INNER | IS | ISNULL
  | JOIN | LEFT | LIKE | NATURAL | NOTNULL | OUTER
  | OVERLAPS | RIGHT | SIMILAR | TABLESAMPLE | VERBOSE
  ;

reservedKeyword
  : ALL | ANALYSE | ANALYZE | AND | ANY | ARRAY
  | AS | ASC | ASYMMETRIC | BOTH | CASE | CAST
  | CHECK | COLLATE | COLUMN | CONSTRAINT | CREATE | CURRENT_CATALOG
  | CURRENT_DATE | CURRENT_ROLE | CURRENT_TIME | CURRENT_TIMESTAMP | CURRENT_USER | DEFAULT
  | DEFERRABLE | DESC | DISTINCT | DO | ELSE | END
  | EXCEPT | FALSE | FETCH | FOR | FOREIGN | FROM
  | GRANT | GROUP | HAVING | IN | INITIALLY | INTERSECT
  | INTO | LATERAL | LEADING | LIMIT | LOCALTIME | LOCALTIMESTAMP
  | NOT | NULL | OFFSET | ON | ONLY | OR
  | ORDER | PLACING | PRIMARY | REFERENCES | RETURNING | SELECT
  | SESSION_USER | SOME | SYMMETRIC | SYSTEM_USER | TABLE | THEN
  | TO | TRAILING | TRUE | UNION | UNIQUE | USER
  | USING | VARIADIC | WHEN | WHERE | WINDOW | WITH
  ;

bareLabelKeyword
  : ABORT | ABSENT | ABSOLUTE | ACCESS | ACTION | ADD
  | ADMIN | AFTER | AGGREGATE | ALL | ALSO | ALTER
  | ALWAYS | ANALYSE | ANALYZE | AND | ANY | ASC
  | ASENSITIVE | ASSERTION | ASSIGNMENT | ASYMMETRIC | AT | ATOMIC
  | ATTACH | ATTRIBUTE | AUTHORIZATION | BACKWARD | BEFORE | BEGIN
  | BETWEEN | BIGINT | BINARY | BIT | BOOLEAN | BOTH
  | BREADTH | BY | CACHE | CALL | CALLED | CASCADE
  | CASCADED | CASE | CAST | CATALOG | CHAIN | CHARACTERISTICS
  | CHECK | CHECKPOINT | CLASS | CLOSE | CLUSTER | COALESCE
  | COLLATE | COLLATION | COLUMN | COLUMNS | COMMENT | COMMENTS
  | COMMIT | COMMITTED | COMPRESSION | CONCURRENTLY | CONDITIONAL | CONFIGURATION
  | CONFLICT | CONNECTION | CONSTRAINT | CONSTRAINTS | CONTENT | CONTINUE
  | CONVERSION | COPY | COST | CROSS | CSV | CUBE
  | CURRENT | CURRENT_CATALOG | CURRENT_DATE | CURRENT_ROLE | CURRENT_SCHEMA | CURRENT_TIME
  | CURRENT_TIMESTAMP | CURRENT_USER | CURSOR | CYCLE | DATA | DATABASE
  | DEALLOCATE | DEC | DECIMAL | DECLARE | DEFAULT | DEFAULTS
  | DEFERRABLE | DEFERRED | DEFINER | DELETE | DELIMITER | DELIMITERS
  | DEPENDS | DEPTH | DESC | DETACH | DICTIONARY | DISABLE
  | DISCARD | DISTINCT | DO | DOCUMENT | DOMAIN | DOUBLE
  | DROP | EACH | ELSE | EMPTY | ENABLE | ENCODING
  | ENCRYPTED | END | ENFORCED | ENUM | ERROR | ESCAPE
  | EVENT | EXCLUDE | EXCLUDING | EXCLUSIVE | EXECUTE | EXISTS
  | EXPLAIN | EXPRESSION | EXTENSION | EXTERNAL | EXTRACT | FALSE
  | FAMILY | FINALIZE | FIRST | FLOAT | FOLLOWING | FORCE
  | FOREIGN | FORMAT | FORWARD | FREEZE | FULL | FUNCTION
  | FUNCTIONS | GENERATED | GLOBAL | GRANTED | GREATEST | GROUPING
  | GROUPS | HANDLER | HEADER | HOLD | IDENTITY | IF
  | ILIKE | IMMEDIATE | IMMUTABLE | IMPLICIT | IMPORT | IN
  | INCLUDE | INCLUDING | INCREMENT | INDENT | INDEX | INDEXES
  | INHERIT | INHERITS | INITIALLY | INLINE | INNER | INOUT
  | INPUT | INSENSITIVE | INSERT | INSTEAD | INT | INTEGER
  | INTERVAL | INVOKER | IS | ISOLATION | JOIN | JSON
  | JSON_ARRAY | JSON_ARRAYAGG | JSON_EXISTS | JSON_OBJECT | JSON_OBJECTAGG | JSON_QUERY
  | JSON_SCALAR | JSON_SERIALIZE | JSON_TABLE | JSON_VALUE | KEEP | KEY
  | KEYS | LABEL | LANGUAGE | LARGE | LAST | LATERAL
  | LEADING | LEAKPROOF | LEAST | LEFT | LEVEL | LIKE
  | LISTEN | LOAD | LOCAL | LOCALTIME | LOCALTIMESTAMP | LOCATION
  | LOCK | LOCKED | LOGGED | MAPPING | MATCH | MATCHED
  | MATERIALIZED | MAXVALUE | MERGE | MERGE_ACTION | METHOD | MINVALUE
  | MODE | MOVE | NAME | NAMES | NATIONAL | NATURAL
  | NCHAR | NESTED | NEW | NEXT | NFC | NFD
  | NFKC | NFKD | NO | NONE | NORMALIZE | NORMALIZED
  | NOT | NOTHING | NOTIFY | NOWAIT | NULL | NULLIF
  | NULLS | NUMERIC | OBJECT | OBJECTS | OF | OFF
  | OIDS | OLD | OMIT | ONLY | OPERATOR | OPTION
  | OPTIONS | OR | ORDINALITY | OTHERS | OUT | OUTER
  | OVERLAY | OVERRIDING | OWNED | OWNER | PARALLEL | PARAMETER
  | PARSER | PARTIAL | PARTITION | PASSING | PASSWORD | PATH
  | PERIOD | PLACING | PLAN | PLANS | POLICY | POSITION
  | PRECEDING | PREPARE | PREPARED | PRESERVE | PRIMARY | PRIOR
  | PRIVILEGES | PROCEDURAL | PROCEDURE | PROCEDURES | PROGRAM | PUBLICATION
  | QUOTE | QUOTES | RANGE | READ | REAL | REASSIGN
  | RECURSIVE | REF | REFERENCES | REFERENCING | REFRESH | REINDEX
  | RELATIVE | RELEASE | RENAME | REPEATABLE | REPLACE | REPLICA
  | RESET | RESTART | RESTRICT | RETURN | RETURNS | REVOKE
  | RIGHT | ROLE | ROLLBACK | ROLLUP | ROUTINE | ROUTINES
  | ROW | ROWS | RULE | SAVEPOINT | SCALAR | SCHEMA
  | SCHEMAS | SCROLL | SEARCH | SECURITY | SELECT | SEQUENCE
  | SEQUENCES | SERIALIZABLE | SERVER | SESSION | SESSION_USER | SET
  | SETOF | SETS | SHARE | SHOW | SIMILAR | SIMPLE
  | SKIP_KW | SMALLINT | SNAPSHOT | SOME | SOURCE | SQL
  | STABLE | STANDALONE | START | STATEMENT | STATISTICS | STDIN
  | STDOUT | STORAGE | STORED | STRICT | STRING | STRIP
  | SUBSCRIPTION | SUBSTRING | SUPPORT | SYMMETRIC | SYSID | SYSTEM
  | SYSTEM_USER | TABLE | TABLES | TABLESAMPLE | TABLESPACE | TARGET
  | TEMP | TEMPLATE | TEMPORARY | TEXT | THEN | TIES
  | TIME | TIMESTAMP | TRAILING | TRANSACTION | TRANSFORM | TREAT
  | TRIGGER | TRIM | TRUE | TRUNCATE | TRUSTED | TYPE
  | TYPES | UESCAPE | UNBOUNDED | UNCOMMITTED | UNCONDITIONAL | UNENCRYPTED
  | UNIQUE | UNKNOWN | UNLISTEN | UNLOGGED | UNTIL | UPDATE
  | USER | USING | VACUUM | VALID | VALIDATE | VALIDATOR
  | VALUE | VALUES | VARCHAR | VARIADIC | VERBOSE | VERSION
  | VIEW | VIEWS | VIRTUAL | VOLATILE | WHEN | WHITESPACE
  | WORK | WRAPPER | WRITE | XML | XMLATTRIBUTES | XMLCONCAT
  | XMLELEMENT | XMLEXISTS | XMLFOREST | XMLNAMESPACES | XMLPARSE | XMLPI
  | XMLROOT | XMLSERIALIZE | XMLTABLE | YES | ZONE
  ;
