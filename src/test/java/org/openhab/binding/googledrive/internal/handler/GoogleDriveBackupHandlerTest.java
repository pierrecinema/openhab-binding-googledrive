/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.googledrive.internal.handler;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.binding.googledrive.internal.api.dto.DriveFile;

/**
 * Tests for the backup selection of {@link GoogleDriveBackupHandler}.
 *
 * @author Pierrecinema - Initial contribution
 */
@NonNullByDefault
class GoogleDriveBackupHandlerTest {

    private static DriveFile file(String id, String name) {
        DriveFile file = new DriveFile();
        file.id = id;
        file.name = name;
        return file;
    }

    @Test
    void findRemoteSelectsByNameOrLatest() {
        DriveFile first = file("1", "a.zip");
        DriveFile second = file("2", "a.zip");
        DriveFile third = file("3", "b.zip");
        List<DriveFile> oldestFirst = List.of(first, second, third);

        assertSame(third, GoogleDriveBackupHandler.findRemote(oldestFirst, "latest"));
        assertSame(second, GoogleDriveBackupHandler.findRemote(oldestFirst, "a.zip"));
        assertNull(GoogleDriveBackupHandler.findRemote(oldestFirst, "c.zip"));
        assertNull(GoogleDriveBackupHandler.findRemote(List.of(), "latest"));
    }
}
