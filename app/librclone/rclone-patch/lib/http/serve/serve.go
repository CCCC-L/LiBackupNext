// Package serve deals with serving objects over HTTP
//
// ===================================================================================
// 本地补丁版，来源：github.com/rclone/rclone v1.76.1 lib/http/serve/serve.go
//
// 改两处：
//  1. o.Open 失败只在对象确实不存在（fs.ErrorObjectNotFound / os.ErrNotExist）时
//     回 404，其余错误回 500。原版一律 404，连接被拒 / 会话上限这类后端错误被
//     rustic_backend 当成 4xx 不重试，直接判 NotFound 整单失败；回 500 会走
//     retry_notify 重试，重试仍失败才按后端错误上报。
//  2. 下载拷贝从 io.Copy 换成 1 MiB 缓冲的手写循环。io.Copy 默认 32 KiB，且
//     Account.WriteTo / http.response.ReadFrom 会各自抢回内部小缓冲；SMB 单连接
//     吞吐受 缓冲/RTT 限制，32 KiB 单连接只有约 3 MB/s，1 MiB 才能跑满。
//
// ===================================================================================
package serve

import (
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path"
	"strconv"
	"sync"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/accounting"
)

// copyBufferSize 是 GET 下载拷贝的缓冲大小。不能直接用 io.Copy / io.CopyBuffer：
// in 是 *accounting.Account，实现了 WriteTo，w 是 *http.response，实现了 ReadFrom，
// io.Copy 会优先走这两个捷径，把缓冲换回它们自己的 32 KiB / 小缓冲。
const copyBufferSize = 1024 * 1024

var copyBufPool = sync.Pool{
	New: func() any {
		buf := make([]byte, copyBufferSize)
		return &buf
	},
}

// Object serves an fs.Object via HEAD or GET
func Object(w http.ResponseWriter, r *http.Request, o fs.Object) {
	if r.Method != "HEAD" && r.Method != "GET" {
		http.Error(w, http.StatusText(http.StatusMethodNotAllowed), http.StatusMethodNotAllowed)
		return
	}

	// Show that we accept ranges
	w.Header().Set("Accept-Ranges", "bytes")

	// Set content length since we know how long the object is
	if o.Size() >= 0 {
		w.Header().Set("Content-Length", strconv.FormatInt(o.Size(), 10))
	}

	// Set content type
	mimeType := fs.MimeType(r.Context(), o)
	if mimeType == "application/octet-stream" && path.Ext(o.Remote()) == "" {
		// Leave header blank so http server guesses
	} else {
		w.Header().Set("Content-Type", mimeType)
	}

	// Set last modified
	modTime := o.ModTime(r.Context())
	w.Header().Set("Last-Modified", modTime.UTC().Format(http.TimeFormat))

	// Set metadata headers if present
	metadata, err := fs.GetMetadata(r.Context(), o)
	if err != nil {
		fs.Debugf(o, "Request get metadata error: %v", err)
	}
	if metadata != nil {
		if metadata["content-disposition"] != "" {
			w.Header().Set("Content-Disposition", metadata["content-disposition"])
		}
		if metadata["cache-control"] != "" {
			w.Header().Set("Cache-Control", metadata["cache-control"])
		}
		if metadata["content-language"] != "" {
			w.Header().Set("Content-Language", metadata["content-language"])
		}
		if metadata["content-encoding"] != "" {
			w.Header().Set("Content-Encoding", metadata["content-encoding"])
		}
	}

	if r.Method == "HEAD" {
		return
	}

	// Decode Range request if present
	code := http.StatusOK
	size := o.Size()
	var options []fs.OpenOption
	// Like http.ServeContent, ignore ranges on empty objects as some
	// clients send a Range header with every request
	if rangeRequest := r.Header.Get("Range"); rangeRequest != "" && o.Size() != 0 {
		//fs.Debugf(nil, "Range: request %q", rangeRequest)
		option, err := fs.ParseRangeOption(rangeRequest)
		if err != nil {
			fs.Debugf(o, "Get request parse range request error: %v", err)
			http.Error(w, http.StatusText(http.StatusBadRequest), http.StatusBadRequest)
			return
		}
		options = append(options, option)
		offset, limit := option.Decode(o.Size())
		// RFC 9110 section 15.5.17: a range starting at or beyond the
		// end, or ending before it starts, can't be satisfied
		if (option.End >= 0 && option.Start > option.End) || (o.Size() > 0 && offset >= o.Size()) {
			if o.Size() > 0 {
				w.Header().Set("Content-Range", fmt.Sprintf("bytes */%d", o.Size()))
			}
			http.Error(w, http.StatusText(http.StatusRequestedRangeNotSatisfiable), http.StatusRequestedRangeNotSatisfiable)
			return
		}
		end := o.Size() // exclusive
		if limit >= 0 {
			end = offset + limit
		}
		if end > o.Size() {
			end = o.Size()
		}
		size = end - offset
		// fs.Debugf(nil, "Range: offset=%d, limit=%d, end=%d, size=%d (object size %d)", offset, limit, end, size, o.Size())
		// Content-Range: bytes 0-1023/146515
		w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", offset, end-1, o.Size()))
		// fs.Debugf(nil, "Range: Content-Range: %q", w.Header().Get("Content-Range"))
		code = http.StatusPartialContent
	}
	w.Header().Set("Content-Length", strconv.FormatInt(size, 10))

	file, err := o.Open(r.Context(), options...)
	if err != nil {
		if errors.Is(err, fs.ErrorObjectNotFound) || errors.Is(err, os.ErrNotExist) {
			fs.Debugf(o, "Get request open error: %v", err)
			http.Error(w, http.StatusText(http.StatusNotFound), http.StatusNotFound)
			return
		}
		// 后端错误（建连被拒、会话上限、读失败……）不能伪装成 404：
		// 客户端把 4xx 当永久失败不重试，5xx 才会退避重试。
		fs.Errorf(o, "Get request open error: %v", err)
		http.Error(w, http.StatusText(http.StatusInternalServerError), http.StatusInternalServerError)
		return
	}
	tr := accounting.Stats(r.Context()).NewTransfer(o, nil)
	defer func() {
		tr.Done(r.Context(), err)
	}()
	in := tr.Account(r.Context(), file) // account the transfer (no buffering)

	w.WriteHeader(code)

	// 手写拷贝循环 + 1 MiB 缓冲（见文件头说明）。err 复用函数级变量，
	// 让 defer 里的 tr.Done(r.Context(), err) 拿到最终错误。
	bufp := copyBufPool.Get().(*[]byte)
	defer copyBufPool.Put(bufp)
	buf := *bufp

	var n int64
	for {
		nr, readErr := in.Read(buf)
		if nr > 0 {
			nw, writeErr := w.Write(buf[:nr])
			n += int64(nw)
			if writeErr != nil {
				err = writeErr
				break
			}
			if nw != nr {
				err = io.ErrShortWrite
				break
			}
		}
		if readErr != nil {
			if readErr != io.EOF {
				err = readErr
			}
			break
		}
	}
	if err != nil {
		fs.Errorf(o, "Didn't finish writing GET request (wrote %d/%d bytes): %v", n, size, err)
		return
	}
}
