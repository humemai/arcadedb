/*
 * Copyright © 2021-present Arcade Data Ltd (info@arcadedata.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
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
package com.arcadedb.query.postgresql.ast;

/**
 * The options of {@code CREATE SEQUENCE} and {@code ALTER SEQUENCE} (fork issue #477), each {@code null} (or false) when it is not
 * written.
 *
 * @param type          {@code smallint}, {@code integer} or {@code bigint} after {@code AS}
 * @param start         {@code START [WITH]}
 * @param increment     {@code INCREMENT [BY]}
 * @param minimum       {@code MINVALUE}
 * @param noMinimum     {@code NO MINVALUE}
 * @param maximum       {@code MAXVALUE}
 * @param noMaximum     {@code NO MAXVALUE}
 * @param cache         {@code CACHE}, read and checked, never used
 * @param cycle         {@code CYCLE} true, {@code NO CYCLE} false
 * @param restart       whether {@code RESTART} is written
 * @param restartValue  the value after {@code RESTART [WITH]}, {@code null} for the start value
 */
public record SequenceOptions(String type, Long start, Long increment, Long minimum, boolean noMinimum, Long maximum,
                              boolean noMaximum, Long cache, Boolean cycle, boolean restart, Long restartValue) {
}
