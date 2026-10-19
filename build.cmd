@ECHO OFF
CALL mvn package -Dnotes.home="C:/Notes" -Dextlib.version="14.5.1.v00_00_20260302-2103"
CD frontend
CALL npm run build
CD ..
