"""Local TLS SMTP sink. All controls and captured mail IDs live in the disposable test directory."""
import asyncio
import email
import ssl
from pathlib import Path

ROOT = Path("/qa")


async def serve(reader, writer):
    async def reply(line):
        writer.write((line + "\r\n").encode())
        await writer.drain()

    try:
        await reply("220 localhost RoomBook test mailbox")
        while raw := await reader.readline():
            command = raw.decode().strip().split(" ", 1)[0].upper()
            if command == "EHLO":
                await reply("250-localhost\r\n250 AUTH PLAIN")
            elif command == "AUTH":
                await reply("235 Authenticated")
            elif command == "MAIL":
                mode = (ROOT / "mode").read_text().strip()
                if mode == "hold":
                    (ROOT / "holding").touch()
                    await reader.read()
                    return
                await asyncio.sleep(0.3)
                await reply("451 Temporary unavailability" if mode == "fail" else "250 OK")
            elif command == "DATA":
                await reply("354 End data with dot")
                body = bytearray()
                while True:
                    line = await reader.readline()
                    if not line:
                        return
                    if line == b".\r\n":
                        break
                    body.extend(line)
                with (ROOT / "received").open("a") as out:
                    print(email.message_from_bytes(body)["Message-ID"], file=out)
                await reply("250 Accepted")
            elif command == "QUIT":
                await reply("221 Goodbye")
                return
            else:
                await reply("250 OK")
    finally:
        writer.close()


async def main():
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(ROOT / "mail.crt", ROOT / "mail.key")
    server = await asyncio.start_server(serve, "127.0.0.1", 2465, ssl=context)
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    asyncio.run(main())
