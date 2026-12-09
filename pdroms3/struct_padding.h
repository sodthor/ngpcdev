#ifndef NGPC_STRUCT_PADDING_H
#define NGPC_STRUCT_PADDING_H

/* Explicit private-record layout policy; never rewrite the compiler ABI. */
#ifndef NGPC_STRUCT_PADDING
#define NGPC_STRUCT_PADDING 0
#endif
#ifndef NGPC_STRUCT_PADDING_MAX_SIZE
#define NGPC_STRUCT_PADDING_MAX_SIZE 16
#endif
#ifndef NGPC_STRUCT_PADDING_MAX_BYTES
#define NGPC_STRUCT_PADDING_MAX_BYTES 7
#endif
#if NGPC_STRUCT_PADDING_MAX_SIZE < 1 || NGPC_STRUCT_PADDING_MAX_SIZE > 16
#error NGPC_STRUCT_PADDING_MAX_SIZE must be between 1 and 16
#endif
#if NGPC_STRUCT_PADDING_MAX_BYTES < 0 || NGPC_STRUCT_PADDING_MAX_BYTES > 15
#error NGPC_STRUCT_PADDING_MAX_BYTES must be between 0 and 15
#endif
#define NGPC_NEXT_RECORD_SIZE(n) ((n) <= 2 ? 2 : (n) <= 4 ? 4 : (n) <= 8 ? 8 : (n) <= 16 ? 16 : (n))
#define NGPC_RECORD_PADDING(n) ((NGPC_STRUCT_PADDING && NGPC_NEXT_RECORD_SIZE(n) <= NGPC_STRUCT_PADDING_MAX_SIZE && NGPC_NEXT_RECORD_SIZE(n)-(n) <= NGPC_STRUCT_PADDING_MAX_BYTES) ? NGPC_NEXT_RECORD_SIZE(n)-(n) : 0)

#endif